package todo.application

import cats.Monad
import cats.syntax.all.*
import todo.application.port.in.{Result, TodoService}
import todo.application.port.out.{Clock, TodoRepository}
import todo.domain.*

/** Tagless-final decorator around [[TodoService]] that enforces a WIP debt ceiling: once `wipDebtCeiling` or more
  * non-done todos are overdue, creating new todos is blocked until existing debt is cleared.
  */
final class WipDebtGuardTodoService[F[_]: Monad](
    underlying: TodoService[F],
    repository: TodoRepository[F],
    clock: Clock[F],
    wipDebtCeiling: Int
) extends TodoService[F]:

  def create(input: CreateTodo): Result[F, Todo] =
    for
      now <- clock.now
      overdue <- countOverdue(now)
      result <-
        if overdue >= wipDebtCeiling then
          Monad[F].pure(
            Left(
              TodoError.Invalid(
                "debt",
                s"WIP debt ceiling reached ($overdue/$wipDebtCeiling overdue todos): finish or reschedule overdue work first"
              )
            )
          )
        else underlying.create(input)
    yield result

  def get(id: TodoId): Result[F, Todo] = underlying.get(id)

  def list(filter: TodoFilter, limit: Int, offset: Int): Result[F, Page[Todo]] =
    underlying.list(filter, limit, offset)

  def update(id: TodoId, patch: UpdateTodo): Result[F, Todo] =
    underlying.update(id, patch)

  def delete(id: TodoId): Result[F, Unit] = underlying.delete(id)

  private def countOverdue(now: java.time.Instant): F[Long] =
    for
      pending <- repository.count(TodoFilter(status = Some(TodoStatus.Pending), dueBefore = Some(now)))
      inProgress <- repository.count(TodoFilter(status = Some(TodoStatus.InProgress), dueBefore = Some(now)))
    yield pending + inProgress

object WipDebtGuardTodoService:

  def apply[F[_]: Monad](
      underlying: TodoService[F],
      repository: TodoRepository[F],
      clock: Clock[F],
      wipDebtCeiling: Int
  ): TodoService[F] =
    new WipDebtGuardTodoService[F](underlying, repository, clock, wipDebtCeiling)
