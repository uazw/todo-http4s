package todo.adapter.out.postgres

import cats.data.NonEmptyList
import cats.effect.kernel.MonadCancelThrow
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import java.time.Instant
import java.util.UUID
import todo.adapter.out.postgres.StatusColumn.given
import todo.application.port.out.TodoRepository
import todo.domain.*

/** doobie interpreter of [[TodoRepository]].
  *
  * The row type is mapped once, in the `Read[Todo]` given below, and every query selects the same column list, so
  * adding a column is a single-place change.
  */
final class DoobieTodoRepository[F[_]: MonadCancelThrow](xa: Transactor[F]) extends TodoRepository[F]:

  private val columns: Fragment =
    fr"id, title, description, status, due_at, created_at, updated_at, estimate_minutes"

  /** `doobie.postgres.implicits` maps java.time types through the driver's own `setObject`/`getObject` support, so
    * `Instant` reaches `TIMESTAMPTZ` as an absolute instant. Routing it through `java.sql.Timestamp` instead would
    * reinterpret it in the JVM's default zone — a bug that only shows up in production, on a machine that is not in
    * UTC.
    */
  private given Read[Todo] =
    Read[(UUID, String, Option[String], TodoStatus, Option[Instant], Instant, Instant, Option[Int])].map:
      case (id, title, description, status, dueAt, createdAt, updatedAt, estimateMinutes) =>
        Todo(
          id = TodoId(id),
          title = title,
          description = description,
          status = status,
          dueAt = dueAt,
          createdAt = createdAt,
          updatedAt = updatedAt,
          estimateMinutes = estimateMinutes
        )

  private def where(filter: TodoFilter): Fragment =
    Fragments.whereAndOpt(
      filter.status.map(s => fr"status = $s"),
      filter.search.filter(_.trim.nonEmpty).map(q => fr"(title ILIKE ${like(q)} OR description ILIKE ${like(q)})"),
      filter.dueBefore.map(d => fr"due_at <= $d")
    )

  /** `%` and `_` typed by a user must match literally, not as wildcards. */
  private def like(raw: String): String =
    "%" + raw.trim.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

  private def insertDependencies(todoId: TodoId, blockers: Set[TodoId]): ConnectionIO[Unit] =
    blockers.toList.traverse_(blocker =>
      sql"INSERT INTO todo_dependencies (todo_id, blocked_by_id) VALUES (${todoId.value}, ${blocker.value})".update.run.void
    )

  private def loadDependencies(ids: List[TodoId]): ConnectionIO[Map[TodoId, Set[TodoId]]] =
    NonEmptyList.fromList(ids.map(_.value)) match
      case None      => Map.empty[TodoId, Set[TodoId]].pure[ConnectionIO]
      case Some(nel) =>
        val query =
          fr"SELECT todo_id, blocked_by_id FROM todo_dependencies WHERE" ++ Fragments.in(fr"todo_id", nel)
        query
          .query[(UUID, UUID)]
          .to[List]
          .map: pairs =>
            pairs.groupMap(p => TodoId(p._1))(p => TodoId(p._2)).view.mapValues(_.toSet).toMap

  def insert(todo: Todo): F[Todo] =
    val program = for
      _ <- sql"""INSERT INTO todos ($columns)
                 VALUES (${todo.id.value}, ${todo.title}, ${todo.description},
                         ${todo.status}, ${todo.dueAt},
                         ${todo.createdAt}, ${todo.updatedAt}, ${todo.estimateMinutes})""".update.run
      _ <- insertDependencies(todo.id, todo.blockedBy)
    yield todo
    program.transact(xa)

  def find(id: TodoId): F[Option[Todo]] =
    val program = for
      maybeTodo <- (fr"SELECT" ++ columns ++ fr"FROM todos WHERE id = ${id.value}").query[Todo].option
      result <- maybeTodo match
        case None       => Option.empty[Todo].pure[ConnectionIO]
        case Some(todo) =>
          loadDependencies(List(todo.id)).map(deps => Some(todo.copy(blockedBy = deps.getOrElse(todo.id, Set.empty))))
    yield result
    program.transact(xa)

  def list(filter: TodoFilter, limit: Int, offset: Int): F[List[Todo]] =
    val program = for
      rows <- (fr"SELECT" ++ columns ++ fr"FROM todos" ++ where(filter) ++
        fr"ORDER BY created_at DESC, id ASC LIMIT $limit OFFSET $offset").query[Todo].to[List]
      deps <- loadDependencies(rows.map(_.id))
    yield rows.map(todo => todo.copy(blockedBy = deps.getOrElse(todo.id, Set.empty)))
    program.transact(xa)

  def count(filter: TodoFilter): F[Long] =
    (fr"SELECT count(*) FROM todos" ++ where(filter))
      .query[Long]
      .unique
      .transact(xa)

  def replace(todo: Todo): F[Option[Todo]] =
    val program = for
      rows <- sql"""UPDATE todos
                    SET title = ${todo.title},
                        description = ${todo.description},
                        status = ${todo.status},
                        due_at = ${todo.dueAt},
                        updated_at = ${todo.updatedAt},
                        estimate_minutes = ${todo.estimateMinutes}
                    WHERE id = ${todo.id.value}""".update.run
      updated <-
        if rows > 0 then
          for
            _ <- sql"DELETE FROM todo_dependencies WHERE todo_id = ${todo.id.value}".update.run
            _ <- insertDependencies(todo.id, todo.blockedBy)
          yield Some(todo)
        else Option.empty[Todo].pure[ConnectionIO]
    yield updated
    program.transact(xa)

  def delete(id: TodoId): F[Boolean] =
    sql"DELETE FROM todos WHERE id = ${id.value}".update.run
      .transact(xa)
      .map(_ > 0)

object DoobieTodoRepository:

  def apply[F[_]: MonadCancelThrow](xa: Transactor[F]): TodoRepository[F] =
    new DoobieTodoRepository[F](xa)
