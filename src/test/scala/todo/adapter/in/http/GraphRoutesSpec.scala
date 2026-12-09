package todo.adapter.in.http

import cats.effect.IO
import io.circe.Json
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*
import todo.TestStack
import todo.TestStack.Fixture as Stack

class GraphRoutesSpec extends munit.CatsEffectSuite:

  private def withStack(test: Stack => IO[Unit]): IO[Unit] =
    TestStack.create().flatMap(test)

  private def send(stack: Stack, req: Request[IO]): IO[Response[IO]] =
    stack.http.run(req)

  test("GET /api/todos/next returns 204 when empty, then recommends the critical-path head"):
    withStack: f =>
      for
        emptyResp <- send(f, Request[IO](Method.GET, uri"/api/todos/next"))
        firstResp <- send(
          f,
          Request[IO](Method.POST, uri"/api/todos").withEntity(
            Json.obj("title" -> Json.fromString("setup db"), "estimateMinutes" -> Json.fromInt(45))
          )
        )
        firstJson <- firstResp.as[Json]
        firstId = firstJson.hcursor.get[String]("id").toOption.get
        secondResp <- send(
          f,
          Request[IO](Method.POST, uri"/api/todos").withEntity(
            Json.obj(
              "title" -> Json.fromString("run migrations"),
              "estimateMinutes" -> Json.fromInt(60),
              "blockedBy" -> Json.arr(Json.fromString(firstId))
            )
          )
        )
        secondJson <- secondResp.as[Json]
        secondId = secondJson.hcursor.get[String]("id").toOption.get
        cycleResp <- send(
          f,
          Request[IO](Method.PATCH, Uri.unsafeFromString(s"/api/todos/$firstId")).withEntity(
            Json.obj("blockedBy" -> Json.arr(Json.fromString(secondId)))
          )
        )
        nextResp <- send(f, Request[IO](Method.GET, uri"/api/todos/next"))
        nextJson <- nextResp.as[Json]
        graphResp <- send(f, Request[IO](Method.GET, uri"/api/todos/graph"))
        graphJson <- graphResp.as[Json]
        mermaidResp <- send(f, Request[IO](Method.GET, Uri.unsafeFromString("/api/todos/graph?format=mermaid")))
        mermaidText <- mermaidResp.as[String]
        htmlResp <- send(f, Request[IO](Method.GET, uri"/graph"))
        html <- htmlResp.as[String]
      yield
        assertEquals(emptyResp.status, Status.NoContent)
        assertEquals(secondResp.status, Status.Created)
        assertEquals(cycleResp.status, Status.BadRequest)
        assertEquals(nextResp.status, Status.Ok)
        assertEquals(nextJson.hcursor.downField("todo").get[String]("id").toOption, Some(firstId))
        assertEquals(nextJson.hcursor.get[Int]("criticalPathMinutes").toOption, Some(105))
        assertEquals(graphResp.status, Status.Ok)
        assert(graphJson.hcursor.get[String]("mermaid").toOption.exists(_.contains("flowchart TD")))
        assertEquals(mermaidResp.status, Status.Ok)
        assert(mermaidText.contains("setup db (45m)"))
        assert(mermaidText.contains("-->"))
        assertEquals(htmlResp.status, Status.Ok)
        assert(html.contains("mermaid"))
