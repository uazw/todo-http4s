package todo.domain

import java.time.{Duration, Instant}
import scala.collection.mutable

/** Recommendation produced by the critical-path / earliest-slack solver. */
final case class NextTaskRecommendation(
    todo: Todo,
    criticalPath: List[Todo],
    criticalPathMinutes: Int,
    unblocksCount: Int,
    effectiveDueAt: Option[Instant],
    reason: String
)

/** Full graph summary for visualization and scheduling. */
final case class TodoGraphSummary(
    mermaid: String,
    criticalPath: List[Todo],
    actionable: List[Todo],
    topologicalOrder: List[Todo]
)

/** Pure dependency-DAG algorithms: cycle detection, topological sort, critical-path scheduling, and Mermaid rendering.
  */
object TodoGraph:

  val DefaultEstimateMinutes: Int = 30

  def effectiveEstimate(todo: Todo): Int =
    todo.estimateMinutes.getOrElse(DefaultEstimateMinutes)

  /** Validates that setting `todoId.blockedBy = requested` introduces no self-dependency, missing reference, or cycle.
    */
  def validateDependencies(
      todoId: TodoId,
      requested: Set[TodoId],
      existingById: Map[TodoId, Todo]
  ): Either[TodoError, Set[TodoId]] =
    if requested.contains(todoId) then Left(TodoError.Invalid("blockedBy", "a todo cannot depend on itself"))
    else
      requested.find(dep => !existingById.contains(dep)) match
        case Some(missing) =>
          Left(TodoError.Invalid("blockedBy", s"blocker '${missing.value}' does not exist"))
        case None =>
          if reaches(requested, target = todoId, existingById) then
            Left(TodoError.Invalid("blockedBy", "dependency would create a cycle"))
          else Right(requested)

  private def reaches(start: Set[TodoId], target: TodoId, byId: Map[TodoId, Todo]): Boolean =
    val visited = mutable.Set.empty[TodoId]
    val stack = mutable.ArrayDeque.from(start)
    var found = false
    while stack.nonEmpty && !found do
      val current = stack.removeLast()
      if current == target then found = true
      else if visited.add(current) then byId.get(current).foreach(_.blockedBy.foreach(stack.append))
    found

  /** Active (non-done) todos whose blockers are all done (or no longer present). */
  def actionable(todos: List[Todo]): List[Todo] =
    val byId = todos.map(t => t.id -> t).toMap
    todos
      .filter: todo =>
        todo.status != TodoStatus.Done &&
          todo.blockedBy.forall(depId => byId.get(depId).forall(_.status == TodoStatus.Done))
      .sortBy(t => (t.createdAt.toEpochMilli, t.id.value.toString))

  /** Deterministic Kahn topological ordering where blockers appear before the todos they block. */
  def topologicalOrder(todos: List[Todo]): List[Todo] =
    val byId = todos.map(t => t.id -> t).toMap
    val inDegree = mutable.Map.from(todos.map(t => t.id -> t.blockedBy.count(byId.contains)))
    val dependents = mutable.Map.empty[TodoId, List[TodoId]].withDefaultValue(Nil)
    for
      todo <- todos
      blocker <- todo.blockedBy
      if byId.contains(blocker)
    do dependents(blocker) = todo.id :: dependents(blocker)

    given Ordering[Todo] = Ordering.by(t => (t.createdAt.toEpochMilli, t.id.value.toString))
    val ready = mutable.TreeSet.empty[Todo]
    todos.filter(t => inDegree(t.id) == 0).foreach(ready.add)

    val ordered = List.newBuilder[Todo]
    while ready.nonEmpty do
      val next = ready.head
      ready.remove(next)
      ordered += next
      for depId <- dependents(next.id) do
        val updated = inDegree(depId) - 1
        inDegree(depId) = updated
        if updated == 0 then ready.add(byId(depId))

    val result = ordered.result()
    if result.size == todos.size then result
    else
      val seen = result.map(_.id).toSet
      result ++ todos.filterNot(t => seen.contains(t.id)).sortBy(_.id.value.toString)

  /** Computes the single highest-leverage actionable todo using critical-path duration and downstream deadline slack.
    */
  def recommendNext(todos: List[Todo], now: Instant): Option[NextTaskRecommendation] =
    val active = todos.filter(_.status != TodoStatus.Done)
    val activeById = active.map(t => t.id -> t).toMap
    val ready = actionable(todos)
    if ready.isEmpty then None
    else
      val dependents = buildDependents(active, activeById)
      val memoPath = mutable.Map.empty[TodoId, (Int, List[Todo])]

      def longestChain(id: TodoId, visiting: Set[TodoId]): (Int, List[Todo]) =
        memoPath.get(id) match
          case Some(cached) => cached
          case None         =>
            val node = activeById(id)
            val weight = effectiveEstimate(node)
            val children = dependents(id).filterNot(visiting.contains)
            val bestChild = children
              .map(childId => longestChain(childId, visiting + id))
              .sortBy((mins, chain) => (-mins, -chain.length, chain.headOption.map(_.id.value.toString).getOrElse("")))
              .headOption
            val computed = bestChild match
              case None                  => (weight, List(node))
              case Some((cMins, cChain)) => (weight + cMins, node :: cChain)
            memoPath(id) = computed
            computed

      def transitiveDependents(id: TodoId): Set[TodoId] =
        val seen = mutable.Set.empty[TodoId]
        val stack = mutable.ArrayDeque.from(dependents(id))
        while stack.nonEmpty do
          val curr = stack.removeLast()
          if seen.add(curr) then dependents(curr).foreach(stack.append)
        seen.toSet

      val candidates = ready.map: todo =>
        val (cpMinutes, cpChain) = longestChain(todo.id, Set.empty)
        val downstream = transitiveDependents(todo.id)
        val effectiveDue = (todo.dueAt.toList ++ downstream.toList.flatMap(activeById(_).dueAt)).minOption
        val slackMinutes = effectiveDue.map(due => Duration.between(now, due).toMinutes - cpMinutes.toLong)
        val behindSchedule = slackMinutes.exists(_ <= 0L)
        val reason =
          if behindSchedule then
            s"behind schedule on critical path (${cpMinutes}m remaining, unblocks ${downstream.size} downstream task(s))"
          else if downstream.nonEmpty then
            s"leads critical path (${cpMinutes}m across ${cpChain.length} task(s), unblocks ${downstream.size} downstream task(s))"
          else s"highest remaining estimate (${cpMinutes}m) among actionable tasks"
        val rec = NextTaskRecommendation(todo, cpChain, cpMinutes, downstream.size, effectiveDue, reason)
        (rec, behindSchedule, slackMinutes)

      val best = candidates.minBy: (rec, behindSchedule, slackMinutes) =>
        (
          if behindSchedule then 0 else 1,
          if behindSchedule then slackMinutes.getOrElse(Long.MaxValue) else 0L,
          -rec.criticalPathMinutes,
          rec.effectiveDueAt.map(_.toEpochMilli).getOrElse(Long.MaxValue),
          -rec.unblocksCount,
          rec.todo.createdAt.toEpochMilli,
          rec.todo.id.value.toString
        )

      Some(best._1)

  /** Builds a complete graph summary including Mermaid flowchart syntax. */
  def summarize(todos: List[Todo], now: Instant): TodoGraphSummary =
    val next = recommendNext(todos, now)
    val cp = next.map(_.criticalPath).getOrElse(Nil)
    val cpIds = cp.map(_.id).toSet
    TodoGraphSummary(
      mermaid = toMermaid(todos, cpIds),
      criticalPath = cp,
      actionable = actionable(todos),
      topologicalOrder = topologicalOrder(todos)
    )

  def toMermaid(todos: List[Todo], criticalPathIds: Set[TodoId]): String =
    val ordered = topologicalOrder(todos)
    val ids = ordered.map(_.id).toSet
    val lines = List.newBuilder[String]
    lines += "flowchart TD"
    for todo <- ordered do
      val nodeKey = mermaidId(todo.id)
      val est = todo.estimateMinutes.map(m => s" (${m}m)").getOrElse("")
      val label = sanitizeMermaidLabel(s"${todo.title}$est")
      lines += s"  $nodeKey[\"$label\"]"
      val cls =
        if criticalPathIds.contains(todo.id) then "critical"
        else
          todo.status match
            case TodoStatus.Done       => "done"
            case TodoStatus.InProgress => "inProgress"
            case TodoStatus.Pending    => "pending"
      lines += s"  class $nodeKey $cls"
    for
      todo <- ordered
      blocker <- todo.blockedBy.toList.sortBy(_.value.toString)
      if ids.contains(blocker)
    do lines += s"  ${mermaidId(blocker)} --> ${mermaidId(todo.id)}"
    lines += "  classDef done fill:#d1fae5,stroke:#059669,color:#065f46"
    lines += "  classDef inProgress fill:#dbeafe,stroke:#2563eb,color:#1e3a8a"
    lines += "  classDef pending fill:#f3f4f6,stroke:#6b7280,color:#111827"
    lines += "  classDef critical fill:#fee2e2,stroke:#dc2626,stroke-width:3px,color:#7f1d1d"
    lines.result().mkString("\n")

  private def buildDependents(active: List[Todo], activeById: Map[TodoId, Todo]): Map[TodoId, List[TodoId]] =
    val map = mutable.Map.empty[TodoId, List[TodoId]].withDefaultValue(Nil)
    for
      todo <- active
      blocker <- todo.blockedBy
      if activeById.contains(blocker)
    do map(blocker) = todo.id :: map(blocker)
    map.toMap.withDefaultValue(Nil)

  private def mermaidId(id: TodoId): String =
    "t_" + id.value.toString.replace("-", "")

  private def sanitizeMermaidLabel(raw: String): String =
    raw.replace("\"", "'").replace("\n", " ").replace("\r", " ")
