package todo.domain

import java.time.Instant

/** A single hypothetical action executed inside a parallel-universe simulation. */
enum SimulationStep:
  case Create(input: CreateTodo)
  case Update(id: TodoId, patch: UpdateTodo)
  case Delete(id: TodoId)
  case AdvanceClock(seconds: Long)
  case JumpTo(at: Instant)

/** Result of executing one [[SimulationStep]] inside the simulated world. */
enum SimulationStepOutcome:
  case Created(todo: Todo)
  case Updated(todo: Todo)
  case Deleted(id: TodoId)
  case ClockChanged(from: Instant, to: Instant)
  case Failed(error: TodoError)

/** One entry in the execution trace produced by a simulation run. */
final case class SimulationStepTrace(
    index: Int,
    timestamp: Instant,
    outcome: SimulationStepOutcome
)

/** Before/after pair for a todo modified during a simulation. */
final case class TodoChange(before: Todo, after: Todo)

/** Structural diff between the real snapshot at simulation start and the final simulated world. */
final case class SimulationDiff(
    added: List[Todo],
    updated: List[TodoChange],
    removed: List[Todo]
)

object SimulationDiff:

  private val byRecency: Todo => (Long, String) =
    todo => (-todo.createdAt.toEpochMilli, todo.id.value.toString)

  def compute(before: Map[TodoId, Todo], after: Map[TodoId, Todo]): SimulationDiff =
    val added = after
      .collect:
        case (id, todo) if !before.contains(id) => todo
      .toList
      .sortBy(byRecency)
    val removed = before
      .collect:
        case (id, todo) if !after.contains(id) => todo
      .toList
      .sortBy(byRecency)
    val updated = after
      .collect:
        case (id, next) if before.get(id).exists(_ != next) => TodoChange(before(id), next)
      .toList
      .sortBy(change => byRecency(change.after))
    SimulationDiff(added, updated, removed)

/** Full report returned by a parallel-universe dry-run simulation. */
final case class SimulationReport(
    initialTime: Instant,
    finalTime: Instant,
    steps: List[SimulationStepTrace],
    diff: SimulationDiff,
    finalTodos: List[Todo]
)
