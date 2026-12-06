package todo.adapter.in.http

import cats.effect.IO
import io.circe.Json
import java.time.Instant
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*
import todo.TestStack
import todo.TestStack.Fixture as Stack

class CodebaseSyncRoutesSpec extends munit.CatsEffectSuite:

  private val now = Instant.parse("2026-06-15T12:00:00Z")

  private def withStack(test: Stack => IO[Unit]): IO[Unit] =
    TestStack.create(start = now).flatMap(test)

  private def send(fixture: Stack, request: Request[IO]): IO[Response[IO]] =
    fixture.http.run(request)

  test("POST /api/todos/sync-comments returns 200 when no TODO is overdue or failOnOverdue is false"):
    withStack: f =>
      val payload = Json.obj(
        "failOnOverdue" -> Json.False,
        "comments" -> Json.arr(
          Json.obj(
            "file" -> Json.fromString("src/Main.scala"),
            "line" -> Json.fromInt(42),
            "title" -> Json.fromString("upgrade driver"),
            "dueAt" -> Json.fromString("2026-06-01T00:00:00Z")
          )
        )
      )
      for
        response <- send(f, Request[IO](Method.POST, uri"/api/todos/sync-comments").withEntity(payload))
        json <- response.as[Json]
      yield
        assertEquals(response.status, Status.Ok)
        assertEquals(json.hcursor.downField("created").as[List[Json]].toOption.map(_.length), Some(1))
        assertEquals(json.hcursor.downField("overdue").as[List[Json]].toOption.map(_.length), Some(1))

  test("POST /api/todos/sync-comments returns 409 Conflict when failOnOverdue is true and debt exists"):
    withStack: f =>
      val payload = Json.obj(
        "failOnOverdue" -> Json.True,
        "comments" -> Json.arr(
          Json.obj(
            "file" -> Json.fromString("src/Main.scala"),
            "line" -> Json.fromInt(42),
            "title" -> Json.fromString("pay down debt"),
            "dueAt" -> Json.fromString("2026-01-01T00:00:00Z")
          )
        )
      )
      for
        response <- send(f, Request[IO](Method.POST, uri"/api/todos/sync-comments").withEntity(payload))
        json <- response.as[Json]
      yield
        assertEquals(response.status, Status.Conflict)
        assertEquals(json.hcursor.downField("overdue").as[List[Json]].toOption.map(_.length), Some(1))
