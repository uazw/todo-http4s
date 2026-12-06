package todo.adapter.in.mcp

import cats.effect.IO
import io.circe.Json
import io.circe.parser.parse
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*
import todo.TestStack
import todo.TestStack.Fixture as Stack

class McpRoutesSpec extends munit.CatsEffectSuite:

  private def withStack(test: Stack => IO[Unit]): IO[Unit] =
    TestStack.create().flatMap(test)

  private def rpc(stack: Stack, id: Int, method: String, params: Json = Json.obj()): IO[Json] =
    val body = Json.obj(
      "jsonrpc" -> Json.fromString("2.0"),
      "id" -> Json.fromInt(id),
      "method" -> Json.fromString(method),
      "params" -> params
    )
    stack.http.run(Request[IO](Method.POST, uri"/mcp").withEntity(body)).flatMap(_.as[Json])

  test("initialize and tools/list advertise all 5 todo tools"):
    withStack: f =>
      for
        init <- rpc(f, 1, "initialize")
        listed <- rpc(f, 2, "tools/list")
      yield
        assertEquals(
          init.hcursor.downField("result").downField("serverInfo").get[String]("name").toOption,
          Some("todo-service")
        )
        val names = listed.hcursor
          .downField("result")
          .downField("tools")
          .as[List[Json]]
          .toOption
          .get
          .flatMap(_.hcursor.get[String]("name").toOption)
        assertEquals(names, List("todo_create", "todo_get", "todo_list", "todo_update", "todo_delete"))

  test("tools/call runs full CRUD lifecycle through the inbound TodoService port"):
    withStack: f =>
      def callTool(id: Int, name: String, args: Json): IO[Json] =
        rpc(f, id, "tools/call", Json.obj("name" -> Json.fromString(name), "arguments" -> args))

      def toolPayload(response: Json): Json =
        val text = response.hcursor
          .downField("result")
          .downField("content")
          .downArray
          .get[String]("text")
          .toOption
          .get
        parse(text).toOption.get

      for
        createdResp <- callTool(1, "todo_create", Json.obj("title" -> Json.fromString("agent task")))
        created = toolPayload(createdResp)
        todoId = created.hcursor.get[String]("id").toOption.get
        updatedResp <- callTool(
          2,
          "todo_update",
          Json.obj("id" -> Json.fromString(todoId), "status" -> Json.fromString("done"))
        )
        updated = toolPayload(updatedResp)
        listResp <- callTool(3, "todo_list", Json.obj("status" -> Json.fromString("done")))
        listed = toolPayload(listResp)
        delResp <- callTool(4, "todo_delete", Json.obj("id" -> Json.fromString(todoId)))
        deleted = toolPayload(delResp)
      yield
        assertEquals(created.hcursor.get[String]("title").toOption, Some("agent task"))
        assertEquals(updated.hcursor.get[String]("status").toOption, Some("done"))
        assertEquals(listed.hcursor.get[Long]("total").toOption, Some(1L))
        assertEquals(deleted.hcursor.get[Boolean]("deleted").toOption, Some(true))

  test("unknown JSON-RPC method returns -32601"):
    withStack: f =>
      rpc(f, 99, "nope/unknown").map: resp =>
        assertEquals(resp.hcursor.downField("error").get[Int]("code").toOption, Some(-32601))
