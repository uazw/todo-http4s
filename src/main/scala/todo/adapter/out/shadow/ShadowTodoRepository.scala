package todo.adapter.out.shadow

import cats.Monad
import cats.syntax.all.*
import todo.application.port.out.TodoRepository
import todo.domain.*

/** Algebra middleware that dual-writes to a `primary` and `secondary` [[TodoRepository]], compares their answers on
  * every operation, and reports any drift via `onDivergence` while always returning the `primary` result.
  *
  * Useful for zero-downtime storage migrations or live chaos verification across two interpreters (e.g. Postgres vs.
  * Git or in-memory).
  */
final class ShadowTodoRepository[F[_]: Monad](
    primary: TodoRepository[F],
    secondary: TodoRepository[F],
    onDivergence: ShadowTodoRepository.Divergence => F[Unit]
) extends TodoRepository[F]:

  import ShadowTodoRepository.Divergence

  private def check[A](operation: String, primaryResult: A, secondaryResult: A): F[A] =
    if primaryResult == secondaryResult then Monad[F].pure(primaryResult)
    else onDivergence(Divergence(operation, primaryResult.toString, secondaryResult.toString)).as(primaryResult)

  def insert(todo: Todo): F[Todo] =
    for
      p <- primary.insert(todo)
      s <- secondary.insert(todo)
      result <- check("insert", p, s)
    yield result

  def find(id: TodoId): F[Option[Todo]] =
    for
      p <- primary.find(id)
      s <- secondary.find(id)
      result <- check(s"find(${id.value})", p, s)
    yield result

  def list(filter: TodoFilter, limit: Int, offset: Int): F[List[Todo]] =
    for
      p <- primary.list(filter, limit, offset)
      s <- secondary.list(filter, limit, offset)
      result <- check("list", p, s)
    yield result

  def count(filter: TodoFilter): F[Long] =
    for
      p <- primary.count(filter)
      s <- secondary.count(filter)
      result <- check("count", p, s)
    yield result

  def replace(todo: Todo): F[Option[Todo]] =
    for
      p <- primary.replace(todo)
      s <- secondary.replace(todo)
      result <- check(s"replace(${todo.id.value})", p, s)
    yield result

  def delete(id: TodoId): F[Boolean] =
    for
      p <- primary.delete(id)
      s <- secondary.delete(id)
      result <- check(s"delete(${id.value})", p, s)
    yield result

object ShadowTodoRepository:

  final case class Divergence(operation: String, primary: String, secondary: String)

  def apply[F[_]: Monad](
      primary: TodoRepository[F],
      secondary: TodoRepository[F],
      onDivergence: Divergence => F[Unit]
  ): TodoRepository[F] =
    new ShadowTodoRepository[F](primary, secondary, onDivergence)
