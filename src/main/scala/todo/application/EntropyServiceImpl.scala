package todo.application

import cats.Monad
import cats.data.EitherT
import cats.syntax.all.*
import todo.application.port.in.{EntropyService, Result, TodoService}
import todo.application.port.out.{Clock, TodoRepository}
import todo.domain.*

/** Pure `Monad` interpreter of [[EntropyService]]. */
final class EntropyServiceImpl[F[_]: Monad](
    repository: TodoRepository[F],
    todos: TodoService[F],
    clock: Clock[F]
) extends EntropyService[F]:

  import EntropyServiceImpl.PageSize

  def inspect(policy: EntropyPolicy): Result[F, EntropySnapshot] =
    (for
      validPolicy <- EitherT.fromEither[F](Entropy.validatePolicy(policy))
      all <- EitherT.liftF(loadAll(offset = 0, acc = Nil))
      now <- EitherT.liftF(clock.now)
    yield Entropy.evaluate(all, now, validPolicy)).value

  def tick(policy: EntropyPolicy): Result[F, EntropyTickReport] =
    (for
      validPolicy <- EitherT.fromEither[F](Entropy.validatePolicy(policy))
      all <- EitherT.liftF(loadAll(offset = 0, acc = Nil))
      now <- EitherT.liftF(clock.now)
      snapshot = Entropy.evaluate(all, now, validPolicy)
      bankrupted <- snapshot.items
        .filter(_.eligibleForBankruptcy)
        .traverse: entry =>
          val patch = UpdateTodo(
            title = Some(Entropy.bankruptTitle(entry.todo.title)),
            status = Some(TodoStatus.Done)
          )
          EitherT(todos.update(entry.todo.id, patch))
      spawned <- snapshot.items
        .filter(_.eligibleForMitosis)
        .traverse(entry => EitherT(todos.create(Entropy.planMitosis(entry.todo, now))))
      after <- EitherT.liftF(loadAll(offset = 0, acc = Nil))
      postSnapshot = Entropy.evaluate(after, now, validPolicy)
    yield EntropyTickReport(
      evaluatedAt = now,
      bankrupted = bankrupted,
      spawnedMitosis = spawned,
      overdueCount = postSnapshot.overdueCount,
      wipDebtExceeded = postSnapshot.wipDebtExceeded
    )).value

  private def loadAll(offset: Int, acc: List[Todo]): F[List[Todo]] =
    repository
      .list(TodoFilter.all, PageSize, offset)
      .flatMap: batch =>
        if batch.length < PageSize then Monad[F].pure(acc ++ batch)
        else loadAll(offset + batch.length, acc ++ batch)

object EntropyServiceImpl:

  private val PageSize: Int = 500

  def apply[F[_]: Monad](
      repository: TodoRepository[F],
      todos: TodoService[F],
      clock: Clock[F]
  ): EntropyService[F] =
    new EntropyServiceImpl[F](repository, todos, clock)
