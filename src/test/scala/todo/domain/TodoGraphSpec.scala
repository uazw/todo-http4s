package todo.domain

import java.time.Instant
import java.util.UUID
import munit.FunSuite

class TodoGraphSpec extends FunSuite:

  private val now = Instant.parse("2026-06-01T09:00:00Z")

  private def todo(
      title: String,
      blockedBy: Set[TodoId] = Set.empty,
      estimate: Option[Int] = None,
      dueAt: Option[Instant] = None,
      status: TodoStatus = TodoStatus.Pending
  ): Todo =
    Todo(TodoId(UUID.randomUUID()), title, None, status, dueAt, now, now, blockedBy, estimate)

  test("validateDependencies rejects self-loops, missing ids, and transitive cycles"):
    val a = todo("A")
    val b = todo("B", blockedBy = Set(a.id))
    val c = todo("C", blockedBy = Set(b.id))
    val byId = List(a, b, c).map(t => t.id -> t).toMap

    assert(TodoGraph.validateDependencies(a.id, Set(a.id), byId).isLeft)
    assert(TodoGraph.validateDependencies(a.id, Set(TodoId(UUID.randomUUID())), byId).isLeft)
    assert(TodoGraph.validateDependencies(a.id, Set(c.id), byId).isLeft)
    assertEquals(TodoGraph.validateDependencies(c.id, Set(a.id, b.id), byId), Right(Set(a.id, b.id)))

  test("recommendNext picks the actionable head of the longest critical path"):
    val design = todo("design API", estimate = Some(30))
    val build = todo("build service", blockedBy = Set(design.id), estimate = Some(120))
    val deploy = todo("deploy", blockedBy = Set(build.id), estimate = Some(45))
    val sideQuest = todo("tidy desk", estimate = Some(60))

    val rec = TodoGraph.recommendNext(List(sideQuest, deploy, build, design), now).get
    assertEquals(rec.todo.id, design.id)
    assertEquals(rec.criticalPath.map(_.id), List(design.id, build.id, deploy.id))
    assertEquals(rec.criticalPathMinutes, 195)
    assertEquals(rec.unblocksCount, 2)

  test("recommendNext propagates urgent downstream deadlines to upstream blockers"):
    val slowUnrelated = todo("write docs", estimate = Some(180))
    val prereq = todo("provision TLS cert", estimate = Some(20))
    val launch =
      todo("launch prod", blockedBy = Set(prereq.id), estimate = Some(40), dueAt = Some(now.plusSeconds(3000)))

    val rec = TodoGraph.recommendNext(List(slowUnrelated, prereq, launch), now).get
    assertEquals(rec.todo.id, prereq.id)
    assertEquals(rec.effectiveDueAt, launch.dueAt)

  test("toMermaid renders nodes, directed edges, and critical-path styling"):
    val a = todo("step 1", estimate = Some(15))
    val b = todo("step 2", blockedBy = Set(a.id), estimate = Some(25))
    val mermaid = TodoGraph.toMermaid(List(a, b), Set(a.id, b.id))
    assert(mermaid.startsWith("flowchart TD"))
    assert(mermaid.contains("step 1 (15m)"))
    assert(mermaid.contains("step 2 (25m)"))
    assert(mermaid.contains("-->"))
    assert(mermaid.contains("critical"))
