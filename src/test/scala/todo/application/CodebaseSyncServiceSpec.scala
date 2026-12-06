package todo.application

import java.time.{Duration, Instant}
import munit.CatsEffectSuite
import todo.TestStack
import todo.domain.*

class CodebaseSyncServiceSpec extends CatsEffectSuite:

  private val now = Instant.parse("2026-06-15T12:00:00Z")

  private def fixture = TestStack.create(start = now, step = Duration.ofSeconds(1))

  test("parseSource extracts dated and undated TODO comments"):
    val source =
      """package demo
        |// TODO(2026-07-01): drop legacy codec
        |// TODO(2026-07-02T09:30:00Z): rotate cert
        |// TODO: clean up imports
        |val x = 1
        |""".stripMargin
    val parsed = CodebaseTodo.parseSource("src/main/scala/Demo.scala", source)
    assertEquals(parsed.length, 3)
    assertEquals(parsed(0).line, 2)
    assertEquals(parsed(0).title, "drop legacy codec")
    assertEquals(parsed(0).dueAt, Some(Instant.parse("2026-07-01T00:00:00Z")))
    assertEquals(parsed(1).dueAt, Some(Instant.parse("2026-07-02T09:30:00Z")))
    assertEquals(parsed(2).dueAt, None)

  test("sync idempotently creates, updates moved lines, resolves removed comments, and flags overdue items"):
    fixture.flatMap: f =>
      val firstPass = List(
        SourceTodoComment("src/A.scala", 10, "fix race condition", Some(now.minusSeconds(3600))),
        SourceTodoComment("src/B.scala", 20, "add metrics", Some(now.plusSeconds(86400)))
      )
      val secondPass = List(
        SourceTodoComment("src/A.scala", 14, "fix race condition", Some(now.minusSeconds(3600)))
      )
      for
        manual <- f.service.create(CreateTodo("buy coffee"))
        r1 <- f.codebaseSync.sync(firstPass)
        r2 <- f.codebaseSync.sync(secondPass)
        manualAfter <- f.service.get(manual.toOption.get.id)
      yield
        val rep1 = r1.toOption.get
        assertEquals(rep1.created.map(_.title), List("fix race condition", "add metrics"))
        assertEquals(rep1.overdue.map(_.title), List("fix race condition"))

        val rep2 = r2.toOption.get
        assertEquals(rep2.created, Nil)
        assertEquals(rep2.updated.map(_.description), List(Some("[code-todo:src/A.scala:14]")))
        assertEquals(rep2.resolved.map(_.title), List("add metrics"))
        assertEquals(rep2.resolved.map(_.status), List(TodoStatus.Done))
        assertEquals(rep2.overdue.map(_.title), List("fix race condition"))

        // Non-codebase todos are never touched by sync.
        assertEquals(manualAfter.toOption.get.status, TodoStatus.Pending)
