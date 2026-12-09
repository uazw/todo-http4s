package todo.application.port.in

import todo.domain.*

/** Inbound port for inspecting and advancing thermodynamic procrastination physics over the todo list. */
trait EntropyService[F[_]]:

  def inspect(policy: EntropyPolicy): Result[F, EntropySnapshot]

  def tick(policy: EntropyPolicy): Result[F, EntropyTickReport]
