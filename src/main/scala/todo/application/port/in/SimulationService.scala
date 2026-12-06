package todo.application.port.in

import todo.domain.*

/** Inbound port for running pure, isolated what-if simulations against the current todo state without mutating
  * persistence.
  */
trait SimulationService[F[_]]:

  def simulate(steps: List[SimulationStep]): Result[F, SimulationReport]

object SimulationService:

  val MaxSteps: Int = 200
