package todo.application

import java.time.{Duration, Instant}
import java.util.UUID
import munit.CatsEffectSuite
import todo.TestStack
import todo.domain.*

class EntropyServiceSpec extends CatsEffectSuite:

  private val now = Instant.parse("2026-06-15T12:00:00Z")

  private def fixture = TestStack.create(start = now, step = Duration.ofSeconds(1))

  test("tick bankrupts abandoned todos and idempotently spawns mitosis sub-todos for overdue work"):
    fixture.flatMap: f =>
      val abandoned = Todo(
        id = TodoId(UUID.randomUUID()),
        title = "learn Esperanto",
        description = None,
        status = TodoStatus.Pending,
        dueAt = None,
        createdAt = now.minus(Duration.ofDays(45)),
        updatedAt = now.minus(Duration.ofDays(45))
      )
      val overdue = Todo(
        id = TodoId(UUID.randomUUID()),
        title = "file taxes",
        description = None,
        status = TodoStatus.Pending,
        dueAt = Some(now.minus(Duration.ofHours(36))),
        createdAt = now.minus(Duration.ofDays(5)),
        updatedAt = now.minus(Duration.ofDays(2))
      )
      for
        _ <- f.repository.insert(abandoned)
        _ <- f.repository.insert(overdue)
        firstTick <- f.entropyService.tick(EntropyPolicy.Default)
        secondTick <- f.entropyService.tick(EntropyPolicy.Default)
        abandonedAfter <- f.service.get(abandoned.id)
      yield
        val r1 = firstTick.toOption.get
        assertEquals(r1.bankrupted.map(_.id), List(abandoned.id))
        assertEquals(r1.spawnedMitosis.length, 1)
        assert(r1.spawnedMitosis.head.title.contains("file taxes"))
        assertEquals(abandonedAfter.toOption.get.status, TodoStatus.Done)
        assert(abandonedAfter.toOption.get.title.startsWith(Entropy.BankruptcyPrefix))

        // Second tick must be completely idempotent: no duplicate mitosis or bankruptcy.
        val r2 = secondTick.toOption.get
        assertEquals(r2.bankrupted, Nil)
        assertEquals(r2.spawnedMitosis, Nil)

  test("WipDebtGuardTodoService blocks new creates once overdue debt hits ceiling until cleared"):
    fixture.flatMap: f =>
      val guarded = WipDebtGuardTodoService(f.service, f.repository, f.clock, wipDebtCeiling = 2)
      for
        t1 <- guarded.create(CreateTodo("late 1", dueAt = Some(now.minusSeconds(3600))))
        t2 <- guarded.create(CreateTodo("late 2", dueAt = Some(now.minusSeconds(1800))))
        blocked <- guarded.create(CreateTodo("shiny new idea"))
        _ <- guarded.update(t1.toOption.get.id, UpdateTodo(status = Some(TodoStatus.Done)))
        unblocked <- guarded.create(CreateTodo("now allowed"))
      yield
        assert(t1.isRight)
        assert(t2.isRight)
        assertEquals(
          blocked.left.map:
            case TodoError.Invalid(field, _) => field;
            case other                       => other.message
          ,
          Left("debt")
        )
        assert(unblocked.isRight)
