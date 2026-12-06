package todo.adapter.in.http

import cats.effect.IO
import io.circe.Json
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*
import todo.TestStack
import todo.TestStack.Fixture as Stack

class SimulationRoutesSpec extends munit.CatsEffectSuite:

  private def withStack(test: Stack => IO[Unit]): IO[Unit] =
    TestStack.create().flatMap(test)

  private def send(fixture: Stack, request: Request[IO]): IO[Response[IO]] =
    fixture.http.run(request)

  test("POST /api/todos/simulate returns trace and diff without mutating stored todos"):
    withStack: f =>
      for
        createdResp <- send(
          f,
          Request[IO](Method.POST, uri"/api/todos").withEntity(Json.obj("title" -> Json.fromString("real todo")))
        )
        createdJson <- createdResp.as[Json]
        existingId = createdJson.hcursor.get[String]("id").toOption.get
        simBody = Json.obj(
          "steps" -> Json.arr(
            Json.obj("op" -> Json.fromString("advance_clock"), "seconds" -> Json.fromLong(86400)),
            Json.obj("op" -> Json.fromString("create"), "title" -> Json.fromString("hypothetical")),
            Json.obj(
              "op" -> Json.fromString("update"),
              "id" -> Json.fromString(existingId),
              "status" -> Json.fromString("done")
            )
          )
        )
        simResp <- send(f, Request[IO](Method.POST, uri"/api/todos/simulate").withEntity(simBody))
        simJson <- simResp.as[Json]
        afterResp <- send(f, Request[IO](Method.GET, uri"/api/todos"))
        afterJson <- afterResp.as[Json]
      yield
        assertEquals(simResp.status, Status.Ok)
        val cursor = simJson.hcursor
        assertEquals(cursor.downField("steps").as[List[Json]].toOption.map(_.length), Some(3))
        assertEquals(cursor.downField("diff").downField("added").as[List[Json]].toOption.map(_.length), Some(1))
        assertEquals(cursor.downField("diff").downField("updated").as[List[Json]].toOption.map(_.length), Some(1))
        assertEquals(cursor.downField("finalTodos").as[List[Json]].toOption.map(_.length), Some(2))
        // Real store still has only the 1 original pending todo.
        assertEquals(afterJson.hcursor.get[Long]("total").toOption, Some(1L))
        assertEquals(
          afterJson.hcursor.downField("items").downArray.get[String]("status").toOption,
          Some("pending")
        )

  test("POST /api/todos/simulate rejects unknown operations with 400"):
    withStack: f =>
      val badBody = Json.obj("steps" -> Json.arr(Json.obj("op" -> Json.fromString("teleport"))))
      send(f, Request[IO](Method.POST, uri"/api/todos/simulate").withEntity(badBody)).map: response =>
        assertEquals(response.status, Status.BadRequest)

  test("POST /api/todos/simulate rejects a malformed UUID inside an update step"):
    withStack: f =>
      val badBody = Json.obj(
        "steps" -> Json.arr(
          Json.obj("op" -> Json.fromString("update"), "id" -> Json.fromString("not-a-uuid"))
        )
      )
      send(f, Request[IO](Method.POST, uri"/api/todos/simulate").withEntity(badBody)).map: response =>
        assertEquals(response.status, Status.BadRequest)
