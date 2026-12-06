package todo.adapter.out.shadow

import cats.effect.{IO, Ref}
import java.time.Instant
import java.util.UUID
import munit.CatsEffectSuite
import todo.adapter.out.fake.InMemoryTodoRepository
import todo.domain.*

class ShadowTodoRepositorySpec extends CatsEffectSuite:

  private val now = Instant.parse("2026-05-01T10:00:00Z")

  private def todo(title: String): Todo =
    Todo(TodoId(UUID.randomUUID()), title, None, TodoStatus.Pending, None, now, now)

  test("dual-writes stay in sync with zero divergence"):
    for
      primary <- InMemoryTodoRepository.create[IO]
      secondary <- InMemoryTodoRepository.create[IO]
      divergences <- Ref.of[IO, List[ShadowTodoRepository.Divergence]](Nil)
      shadow = ShadowTodoRepository[IO](primary, secondary, d => divergences.update(_ :+ d))
      item = todo("mirror me")
      _ <- shadow.insert(item)
      found <- shadow.find(item.id)
      count <- shadow.count(TodoFilter.all)
      logged <- divergences.get
    yield
      assertEquals(found, Some(item))
      assertEquals(count, 1L)
      assertEquals(logged, Nil)

  test("detects drift in secondary store while still returning primary truth"):
    for
      primary <- InMemoryTodoRepository.create[IO]
      secondary <- InMemoryTodoRepository.create[IO]
      divergences <- Ref.of[IO, List[ShadowTodoRepository.Divergence]](Nil)
      shadow = ShadowTodoRepository[IO](primary, secondary, d => divergences.update(_ :+ d))
      item = todo("drift check")
      _ <- shadow.insert(item)
      // Corrupt secondary out-of-band.
      _ <- secondary.delete(item.id)
      found <- shadow.find(item.id)
      count <- shadow.count(TodoFilter.all)
      logged <- divergences.get
    yield
      assertEquals(found, Some(item))
      assertEquals(count, 1L)
      assertEquals(logged.length, 2)
      assert(logged(0).operation.startsWith("find("))
      assertEquals(logged(1).operation, "count")
