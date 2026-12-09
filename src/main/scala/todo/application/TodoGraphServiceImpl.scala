package todo.application

import cats.Monad
import cats.syntax.all.*
import todo.application.port.in.{Result, TodoGraphService}
import todo.application.port.out.{Clock, TodoRepository}
import todo.domain.*

/** Pure `Monad` interpreter of [[TodoGraphService]]. */
final class TodoGraphServiceImpl[F[_]: Monad](
    repository: TodoRepository[F],
    clock: Clock[F]
) extends TodoGraphService[F]:

  import TodoGraphServiceImpl.PageSize

  def recommendNext: Result[F, Option[NextTaskRecommendation]] =
    for
      todos <- loadAll(offset = 0, acc = Nil)
      now <- clock.now
    yield Right(TodoGraph.recommendNext(todos, now))

  def graph: Result[F, TodoGraphSummary] =
    for
      todos <- loadAll(offset = 0, acc = Nil)
      now <- clock.now
    yield Right(TodoGraph.summarize(todos, now))

  private def loadAll(offset: Int, acc: List[Todo]): F[List[Todo]] =
    repository
      .list(TodoFilter.all, PageSize, offset)
      .flatMap: batch =>
        if batch.length < PageSize then Monad[F].pure(acc ++ batch)
        else loadAll(offset + batch.length, acc ++ batch)

object TodoGraphServiceImpl:

  private val PageSize: Int = 500

  def apply[F[_]: Monad](repository: TodoRepository[F], clock: Clock[F]): TodoGraphService[F] =
    new TodoGraphServiceImpl[F](repository, clock)
