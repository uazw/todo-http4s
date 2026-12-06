package todo.application

import cats.Monad
import cats.data.EitherT
import cats.syntax.all.*
import java.time.Instant
import todo.application.port.in.{CodebaseSyncService, Result, TodoService}
import todo.application.port.out.{Clock, TodoRepository}
import todo.domain.*

/** Idempotently mirrors codebase `// TODO(...)` comments into persisted todos.
  *
  *   - New comments become `Pending` todos tagged with `[code-todo:<file>:<line>]`.
  *   - Existing comments that moved lines, changed deadlines, or reappeared after completion are updated in place.
  *   - Managed todos whose source comment disappeared are automatically marked `Done`.
  *   - Any active synced todo past its `dueAt` timestamp is surfaced in `report.overdue`.
  */
final class CodebaseSyncServiceImpl[F[_]: Monad](
    repository: TodoRepository[F],
    todos: TodoService[F],
    clock: Clock[F]
) extends CodebaseSyncService[F]:

  import CodebaseSyncServiceImpl.*

  def sync(comments: List[SourceTodoComment]): Result[F, CodebaseSyncReport] =
    validateAll(comments) match
      case Left(error)      => Monad[F].pure(Left(error))
      case Right(validated) =>
        (for
          existing <- EitherT.liftF(loadAll(offset = 0, acc = Nil))
          now <- EitherT.liftF(clock.now)
          managed = existing
            .flatMap(todo => CodebaseTodo.parseMarker(todo.description).map(m => (m._1, todo.title) -> todo))
            .toMap
          deduped = validated
            .foldLeft(Vector.empty[SourceTodoComment]): (acc, item) =>
              if acc.exists(c => c.file == item.file && c.title == item.title) then acc else acc :+ item
            .toList
          synced <- upsertAll(deduped, managed)
          (created, updated, active) = synced
          incomingKeys = deduped.map(c => (c.file, c.title)).toSet
          toResolve = managed
            .collect:
              case (key, todo) if !incomingKeys.contains(key) && todo.status != TodoStatus.Done => todo
            .toList
          resolved <- resolveAll(toResolve)
          overdue = active.filter(isOverdue(now))
        yield CodebaseSyncReport(created, updated, resolved, overdue)).value

  private def upsertAll(
      comments: List[SourceTodoComment],
      managed: Map[(String, String), Todo]
  ): EitherT[F, TodoError, (List[Todo], List[Todo], List[Todo])] =
    comments
      .traverse(comment => upsertOne(comment, managed.get((comment.file, comment.title))))
      .map: entries =>
        val created = entries.collect:
          case UpsertOutcome.Created(t) => t
        val updated = entries.collect:
          case UpsertOutcome.Updated(t) => t
        val active = entries.map(_.todo)
        (created, updated, active)

  private def upsertOne(
      comment: SourceTodoComment,
      existing: Option[Todo]
  ): EitherT[F, TodoError, UpsertOutcome] =
    val marker = CodebaseTodo.marker(comment.file, comment.line)
    existing match
      case None =>
        EitherT(todos.create(CreateTodo(comment.title, Some(marker), comment.dueAt)))
          .map(UpsertOutcome.Created.apply)
      case Some(todo) =>
        val needsUpdate =
          todo.description != Some(marker) || todo.dueAt != comment.dueAt || todo.status == TodoStatus.Done
        if !needsUpdate then EitherT.rightT[F, TodoError](UpsertOutcome.Unchanged(todo))
        else
          val patch = UpdateTodo(
            description = Some(Some(marker)),
            status = Option.when(todo.status == TodoStatus.Done)(TodoStatus.Pending),
            dueAt = Some(comment.dueAt)
          )
          EitherT(todos.update(todo.id, patch)).map(UpsertOutcome.Updated.apply)

  private def resolveAll(stale: List[Todo]): EitherT[F, TodoError, List[Todo]] =
    stale.traverse(todo => EitherT(todos.update(todo.id, UpdateTodo(status = Some(TodoStatus.Done)))))

  private def loadAll(offset: Int, acc: List[Todo]): F[List[Todo]] =
    repository
      .list(TodoFilter.all, PageSize, offset)
      .flatMap: batch =>
        if batch.length < PageSize then Monad[F].pure(acc ++ batch)
        else loadAll(offset + batch.length, acc ++ batch)

object CodebaseSyncServiceImpl:

  private val PageSize: Int = 500

  private enum UpsertOutcome(val todo: Todo):
    case Created(override val todo: Todo) extends UpsertOutcome(todo)
    case Updated(override val todo: Todo) extends UpsertOutcome(todo)
    case Unchanged(override val todo: Todo) extends UpsertOutcome(todo)

  def apply[F[_]: Monad](
      repository: TodoRepository[F],
      todos: TodoService[F],
      clock: Clock[F]
  ): CodebaseSyncService[F] =
    new CodebaseSyncServiceImpl[F](repository, todos, clock)

  private def isOverdue(now: Instant)(todo: Todo): Boolean =
    todo.status != TodoStatus.Done && todo.dueAt.exists(!_.isAfter(now))

  private def validateAll(comments: List[SourceTodoComment]): Either[TodoError, List[SourceTodoComment]] =
    comments.zipWithIndex.traverse: (comment, idx) =>
      val cleanFile = Option(comment.file).getOrElse("").trim
      for
        _ <- Either.cond(cleanFile.nonEmpty, (), TodoError.Invalid(s"comments[$idx].file", "must not be blank"))
        _ <- Either.cond(comment.line > 0, (), TodoError.Invalid(s"comments[$idx].line", "must be positive"))
        cleanTitle <- Validation.title(comment.title)
      yield comment.copy(file = cleanFile, title = cleanTitle)
