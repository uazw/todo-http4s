package todo.adapter.in.http

import cats.effect.IO
import io.circe.Json
import java.time.{Duration, Instant}
import java.util.UUID
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*
import todo.TestStack
import todo.TestStack.Fixture as Stack
import todo.domain.*

class EntropyRoutesSpec extends munit.CatsEffectSuite:

  private val now = Instant.parse("2026-06-15T12:00:00Z")

  private def withStack(test: Stack => IO[Unit]): IO[Unit] =
    TestStack.create(start = now).flatMap(test)

  test("GET /api/todos/entropy and POST /api/todos/entropy/tick report physics and execute ticks"):
    withStack: f =>
      val overdue = Todo(
        id = TodoId(UUID.randomUUID()),
        title = "renew passport",
        description = None,
        status = TodoStatus.Pending,
        dueAt = Some(now.minus(Duration.ofHours(48))),
        createdAt = now.minus(Duration.ofDays(3)),
        updatedAt = now.minus(Duration.ofDays(3))
      )
      for
        _ <- f.repository.insert(overdue)
        snapResp <- f.http.run(Request[IO](Method.GET, uri"/api/todos/entropy"))
        snapJson <- snapResp.as[Json]
        tickResp <- f.http.run(Request[IO](Method.POST, uri"/api/todos/entropy/tick"))
        tickJson <- tickResp.as[Json]
      yield
        assertEquals(snapResp.status, Status.Ok)
        assertEquals(snapJson.hcursor.get[Int]("overdueCount").toOption, Some(1))
        assertEquals(tickResp.status, Status.Ok)
        assertEquals(tickJson.hcursor.downField("spawnedMitosis").as[List[Json]].toOption.map(_.length), Some(1))
