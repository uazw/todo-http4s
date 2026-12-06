package todo.application

import java.time.{Duration, Instant}
import java.util.UUID
import munit.CatsEffectSuite
import todo.TestStack
import todo.application.port.in.SimulationService
import todo.domain.*

class SimulationServiceSpec extends CatsEffectSuite:

  private val start = Instant.parse("2026-06-01T09:00:00Z")

  private def fixture = TestStack.create(start = start, step = Duration.ofSeconds(10))

  test("simulate runs hypothetical mutations and time jumps without touching real persistence"):
    fixture.flatMap: f =>
      for
        persisted <- f.service.create(CreateTodo("pay rent"))
        existing = persisted.toOption.get
        secondPersisted <- f.service.create(CreateTodo("buy milk"))
        toDelete = secondPersisted.toOption.get
        reportEither <- f.simulator.simulate(
          List(
            SimulationStep.AdvanceClock(3600),
            SimulationStep.Create(CreateTodo("book flights", Some("window seat"))),
            SimulationStep.Update(existing.id, UpdateTodo(status = Some(TodoStatus.Done))),
            SimulationStep.Delete(toDelete.id),
            SimulationStep.JumpTo(Instant.parse("2026-06-10T12:00:00Z"))
          )
        )
        realAfter <- f.service.list(TodoFilter.all, limit = 50, offset = 0)
      yield
        val report = reportEither.toOption.get
        assertEquals(report.steps.length, 5)
        assertEquals(report.finalTime, Instant.parse("2026-06-10T12:00:00Z"))
        assertEquals(report.diff.added.map(_.title), List("book flights"))
        assertEquals(report.diff.updated.map(_.after.id), List(existing.id))
        assertEquals(report.diff.updated.head.before.status, TodoStatus.Pending)
        assertEquals(report.diff.updated.head.after.status, TodoStatus.Done)
        assertEquals(report.diff.updated.head.after.updatedAt, report.initialTime.plusSeconds(3600))
        assertEquals(report.diff.removed.map(_.id), List(toDelete.id))

        // Real store is completely untouched!
        val realItems = realAfter.toOption.get.items
        assertEquals(realItems.length, 2)
        assertEquals(realItems.find(_.id == existing.id).map(_.status), Some(TodoStatus.Pending))
        assert(realItems.exists(_.id == toDelete.id))

  test("simulate records step errors in the trace without aborting later steps"):
    fixture.flatMap: f =>
      val ghost = TodoId(UUID.randomUUID())
      f.simulator
        .simulate(
          List(
            SimulationStep.Create(CreateTodo("   ")),
            SimulationStep.Delete(ghost),
            SimulationStep.AdvanceClock(-5),
            SimulationStep.Create(CreateTodo("still runs"))
          )
        )
        .map: outcome =>
          val report = outcome.toOption.get
          assert(report.steps(0).outcome.isInstanceOf[SimulationStepOutcome.Failed])
          assert(report.steps(1).outcome.isInstanceOf[SimulationStepOutcome.Failed])
          assert(report.steps(2).outcome.isInstanceOf[SimulationStepOutcome.Failed])
          assert(report.steps(3).outcome.isInstanceOf[SimulationStepOutcome.Created])
          assertEquals(report.diff.added.map(_.title), List("still runs"))

  test("simulate rejects scenarios exceeding MaxSteps"):
    fixture.flatMap: f =>
      val tooMany = List.fill(SimulationService.MaxSteps + 1)(SimulationStep.AdvanceClock(1))
      f.simulator
        .simulate(tooMany)
        .map: outcome =>
          assert(outcome.left.exists(_.isInstanceOf[TodoError.Invalid]))
