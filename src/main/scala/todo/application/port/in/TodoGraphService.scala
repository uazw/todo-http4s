package todo.application.port.in

import todo.domain.*

/** Inbound port for dependency-DAG scheduling and visualization. */
trait TodoGraphService[F[_]]:

  def recommendNext: Result[F, Option[NextTaskRecommendation]]

  def graph: Result[F, TodoGraphSummary]
