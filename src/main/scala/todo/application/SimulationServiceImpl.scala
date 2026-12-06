package todo.application

import cats.Monad
import cats.data.State
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import todo.application.port.in.{Result, SimulationService, TodoService}
import todo.application.port.out.{Clock, IdGen, TodoRepository}
import todo.domain.*

/** Executes hypothetical timelines by re-interpreting the real [[TodoServiceImpl]] inside a pure `State` monad.
  *
  * No business logic is duplicated and no mutation ever reaches the backing [[TodoRepository]]: the current repository
  * state and clock are snapshotted once in `F`, and the entire scenario runs purely in memory.
  */
final class SimulationServiceImpl[F[_]: Monad](
    repository: TodoRepository[F],
    clock: Clock[F],
    ids: IdGen[F]
) extends SimulationService[F]:

  import SimulationServiceImpl.*

  def simulate(steps: List[SimulationStep]): Result[F, SimulationReport] =
    if steps.length > SimulationService.MaxSteps then
      Monad[F].pure(Left(TodoError.Invalid("steps", s"must contain at most ${SimulationService.MaxSteps} steps")))
    else
      for
        initialTodos <- loadSnapshot(offset = 0, acc = Nil)
        initialTime <- clock.now
        seed <- ids.next
      yield
        val initialMap = initialTodos.map(todo => todo.id -> todo).toMap
        val initialWorld = World(initialMap, initialTime, seed, counter = 0L)
        val (finalWorld, traces) = runScenario(steps).run(initialWorld).value
        val finalList =
          finalWorld.todos.values.toList.sortBy(todo => (-todo.createdAt.toEpochMilli, todo.id.value.toString))
        val diff = SimulationDiff.compute(initialMap, finalWorld.todos)
        Right(SimulationReport(initialTime, finalWorld.now, traces, diff, finalList))

  private def loadSnapshot(offset: Int, acc: List[Todo]): F[List[Todo]] =
    repository
      .list(TodoFilter.all, SnapshotPageSize, offset)
      .flatMap: batch =>
        if batch.length < SnapshotPageSize then Monad[F].pure(acc ++ batch)
        else loadSnapshot(offset + batch.length, acc ++ batch)

object SimulationServiceImpl:

  private val SnapshotPageSize: Int = 500

  private type Sim[A] = State[World, A]

  final private case class World(
      todos: Map[TodoId, Todo],
      now: Instant,
      seed: UUID,
      counter: Long
  )

  def apply[F[_]: Monad](
      repository: TodoRepository[F],
      clock: Clock[F],
      ids: IdGen[F]
  ): SimulationService[F] =
    new SimulationServiceImpl[F](repository, clock, ids)

  private val simClock: Clock[Sim] = new Clock[Sim]:
    def now: Sim[Instant] = State.inspect(_.now)

  private val simIds: IdGen[Sim] = new IdGen[Sim]:
    def next: Sim[UUID] = State: world =>
      @annotation.tailrec
      def fresh(seq: Long): (Long, UUID) =
        val candidate = UUID.nameUUIDFromBytes(s"sim:${world.seed}:$seq".getBytes(StandardCharsets.UTF_8))
        if world.todos.contains(TodoId(candidate)) then fresh(seq + 1L)
        else (seq, candidate)

      val (nextCounter, uuid) = fresh(world.counter + 1L)
      (world.copy(counter = nextCounter), uuid)

  private val simRepository: TodoRepository[Sim] = new TodoRepository[Sim]:
    def insert(todo: Todo): Sim[Todo] =
      State(w => (w.copy(todos = w.todos + (todo.id -> todo)), todo))

    def find(id: TodoId): Sim[Option[Todo]] =
      State.inspect(_.todos.get(id))

    def list(filter: TodoFilter, limit: Int, offset: Int): Sim[List[Todo]] =
      State.inspect: world =>
        world.todos.values.toList
          .filter(matches(filter))
          .sortBy(todo => (-todo.createdAt.toEpochMilli, todo.id.value.toString))
          .slice(offset, offset + limit)

    def count(filter: TodoFilter): Sim[Long] =
      State.inspect(_.todos.values.count(matches(filter)).toLong)

    def replace(todo: Todo): Sim[Option[Todo]] =
      State: world =>
        if world.todos.contains(todo.id) then (world.copy(todos = world.todos + (todo.id -> todo)), Some(todo))
        else (world, None)

    def delete(id: TodoId): Sim[Boolean] =
      State(world => (world.copy(todos = world.todos - id), world.todos.contains(id)))

  private val simService: TodoService[Sim] =
    TodoServiceImpl[Sim](simRepository, simClock, simIds)

  private def runScenario(steps: List[SimulationStep]): Sim[List[SimulationStepTrace]] =
    steps.zipWithIndex.traverse: (step, index) =>
      executeStep(step).flatMap: outcome =>
        State.inspect(world => SimulationStepTrace(index, world.now, outcome))

  private def executeStep(step: SimulationStep): Sim[SimulationStepOutcome] = step match
    case SimulationStep.Create(input) =>
      simService.create(input).map(_.fold(SimulationStepOutcome.Failed.apply, SimulationStepOutcome.Created.apply))

    case SimulationStep.Update(id, patch) =>
      simService.update(id, patch).map(_.fold(SimulationStepOutcome.Failed.apply, SimulationStepOutcome.Updated.apply))

    case SimulationStep.Delete(id) =>
      simService.delete(id).map(_.fold(SimulationStepOutcome.Failed.apply, _ => SimulationStepOutcome.Deleted(id)))

    case SimulationStep.AdvanceClock(seconds) =>
      if seconds < 0 then State.pure(SimulationStepOutcome.Failed(TodoError.Invalid("seconds", "must be non-negative")))
      else
        State: world =>
          val nextTime = world.now.plusSeconds(seconds)
          (world.copy(now = nextTime), SimulationStepOutcome.ClockChanged(world.now, nextTime))

    case SimulationStep.JumpTo(at) =>
      State: world =>
        (world.copy(now = at), SimulationStepOutcome.ClockChanged(world.now, at))

  private def matches(filter: TodoFilter)(todo: Todo): Boolean =
    filter.status.forall(_ == todo.status) &&
      filter.dueBefore.forall(due => todo.dueAt.exists(!_.isAfter(due))) &&
      filter.search
        .map(_.trim.toLowerCase)
        .filter(_.nonEmpty)
        .forall: needle =>
          todo.title.toLowerCase.contains(needle) ||
            todo.description.exists(_.toLowerCase.contains(needle))
