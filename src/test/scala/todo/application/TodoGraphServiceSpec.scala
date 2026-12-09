package todo.application

import java.time.{Duration, Instant}
import munit.CatsEffectSuite
import todo.TestStack
import todo.domain.*

class TodoGraphServiceSpec extends CatsEffectSuite:

  private val start = Instant.parse("2026-06-01T09:00:00Z")

  private def fixture = TestStack.create(start = start, step = Duration.ofSeconds(10))

  test("TodoService rejects circular dependencies on update and recommends next task as blockers complete"):
    fixture.flatMap: f =>
      for
        aRes <- f.service.create(CreateTodo("spec", estimateMinutes = Some(30)))
        a = aRes.toOption.get
        bRes <- f.service.create(CreateTodo("code", blockedBy = Set(a.id), estimateMinutes = Some(90)))
        b = bRes.toOption.get
        cycle <- f.service.update(a.id, UpdateTodo(blockedBy = Some(Set(b.id))))
        nextBefore <- f.graphService.recommendNext
        _ <- f.service.update(a.id, UpdateTodo(status = Some(TodoStatus.Done)))
        nextAfter <- f.graphService.recommendNext
      yield
        assertEquals(cycle, Left(TodoError.Invalid("blockedBy", "dependency would create a cycle")))
        assertEquals(nextBefore.toOption.flatten.map(_.todo.id), Some(a.id))
        assertEquals(nextAfter.toOption.flatten.map(_.todo.id), Some(b.id))
