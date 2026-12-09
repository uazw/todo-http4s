package todo.domain

import java.time.Instant
import java.util.UUID
import munit.FunSuite

class EntropySpec extends FunSuite:

  private val now = Instant.parse("2026-06-15T12:00:00Z")

  private def todo(
      title: String,
      status: TodoStatus = TodoStatus.Pending,
      dueAt: Option[Instant] = None,
      createdAt: Instant = now.minusSeconds(3600),
      updatedAt: Instant = now.minusSeconds(3600),
      description: Option[String] = None
  ): Todo =
    Todo(TodoId(UUID.randomUUID()), title, description, status, dueAt, createdAt, updatedAt)

  test("overdue items gain higher gravitational mass than fresh items and done items weigh zero"):
    val fresh = todo("fresh")
    val overdue = todo("overdue", dueAt = Some(now.minusSeconds(36_000)))
    val done = todo("done", status = TodoStatus.Done, dueAt = Some(now.minusSeconds(36_000)))

    val snapshot = Entropy.evaluate(List(fresh, overdue, done), now, EntropyPolicy.Default)
    assertEquals(snapshot.items.map(_.todo.title), List("overdue", "fresh", "done"))
    assert(snapshot.items(0).mass > snapshot.items(1).mass)
    assertEquals(snapshot.items(2).mass, 0.0)
    assertEquals(snapshot.overdueCount, 1)

  test("mitosis children are never eligible for recursive mitosis"):
    val parent = todo("parent", dueAt = Some(now.minusSeconds(48 * 3600)))
    val child = todo(
      "Resolve overdue: parent",
      dueAt = Some(now.minusSeconds(48 * 3600)),
      description = Some(Entropy.mitosisMarker(parent.id) + " spawned")
    )
    val snapshot = Entropy.evaluate(List(parent, child), now, EntropyPolicy.Default)
    assertEquals(snapshot.items.find(_.todo.id == parent.id).map(_.eligibleForMitosis), Some(false))
    assertEquals(snapshot.items.find(_.todo.id == child.id).map(_.eligibleForMitosis), Some(false))
