package todo.adapter.in.mcp

import cats.Monad
import cats.syntax.all.*
import io.circe.*
import io.circe.syntax.*
import java.time.Instant
import todo.application.port.in.{Result, TodoService}
import todo.domain.*

/** Inbound Model Context Protocol (MCP) JSON-RPC 2.0 dispatcher wired directly to [[TodoService]].
  *
  * Lets AI agents create, query, update, and delete todos through the same inbound port as HTTP without touching any
  * business logic or naming a concrete effect type.
  */
final class McpDispatcher[F[_]: Monad](service: TodoService[F]):

  import McpDispatcher.*

  def handle(request: Json): F[Json] =
    val cursor = request.hcursor
    val id = cursor.downField("id").focus.getOrElse(Json.Null)
    cursor.get[String]("method") match
      case Left(_) =>
        Monad[F].pure(errorResponse(id, -32600, "invalid JSON-RPC request: missing method"))
      case Right("initialize") =>
        Monad[F].pure(successResponse(id, initializeResult))
      case Right("ping") =>
        Monad[F].pure(successResponse(id, Json.obj()))
      case Right("tools/list") =>
        Monad[F].pure(successResponse(id, Json.obj("tools" -> toolDefinitions)))
      case Right("tools/call") =>
        handleToolCall(id, cursor.downField("params"))
      case Right(method) =>
        Monad[F].pure(errorResponse(id, -32601, s"method not found: $method"))

  private def handleToolCall(id: Json, params: ACursor): F[Json] =
    val name = params.get[String]("name")
    val args = params.downField("arguments").focus.getOrElse(Json.obj()).hcursor
    name match
      case Left(_) =>
        Monad[F].pure(errorResponse(id, -32602, "tools/call requires params.name"))
      case Right("todo_create") =>
        callCreate(id, args)
      case Right("todo_get") =>
        callGet(id, args)
      case Right("todo_list") =>
        callList(id, args)
      case Right("todo_update") =>
        callUpdate(id, args)
      case Right("todo_delete") =>
        callDelete(id, args)
      case Right(unknown) =>
        Monad[F].pure(errorResponse(id, -32602, s"unknown tool: $unknown"))

  private def callCreate(id: Json, args: HCursor): F[Json] =
    val decoded = for
      title <- args.get[String]("title")
      description <- args.get[Option[String]]("description")
      dueAt <- args.get[Option[Instant]]("dueAt")
    yield CreateTodo(title, description, dueAt)

    decoded match
      case Left(err)    => Monad[F].pure(errorResponse(id, -32602, err.message))
      case Right(input) => renderResult(id, service.create(input))(encodeTodo)

  private def callGet(id: Json, args: HCursor): F[Json] =
    parseTodoId(args) match
      case Left(message) => Monad[F].pure(errorResponse(id, -32602, message))
      case Right(todoId) => renderResult(id, service.get(todoId))(encodeTodo)

  private def callList(id: Json, args: HCursor): F[Json] =
    val parsed = for
      rawStatus <- args.get[Option[String]]("status").left.map(_.message)
      status <- rawStatus.traverse(parseStatus)
      search <- args.get[Option[String]]("q").left.map(_.message)
      dueBefore <- args.get[Option[Instant]]("dueBefore").left.map(_.message)
      limit <- args.getOrElse[Int]("limit")(TodoService.DefaultLimit).left.map(_.message)
      offset <- args.getOrElse[Int]("offset")(0).left.map(_.message)
    yield (TodoFilter(status, search, dueBefore), limit, offset)

    parsed match
      case Left(message)                  => Monad[F].pure(errorResponse(id, -32602, message))
      case Right((filter, limit, offset)) =>
        renderResult(id, service.list(filter, limit, offset))(encodePage)

  private def callUpdate(id: Json, args: HCursor): F[Json] =
    val parsed = for
      todoId <- parseTodoId(args)
      title <- args.get[Option[String]]("title").left.map(_.message)
      description <- patchField[String](args, "description").left.map(_.message)
      rawStatus <- args.get[Option[String]]("status").left.map(_.message)
      status <- rawStatus.traverse(parseStatus)
      dueAt <- patchField[Instant](args, "dueAt").left.map(_.message)
    yield (todoId, UpdateTodo(title, description, status, dueAt))

    parsed match
      case Left(message)          => Monad[F].pure(errorResponse(id, -32602, message))
      case Right((todoId, patch)) => renderResult(id, service.update(todoId, patch))(encodeTodo)

  private def callDelete(id: Json, args: HCursor): F[Json] =
    parseTodoId(args) match
      case Left(message) => Monad[F].pure(errorResponse(id, -32602, message))
      case Right(todoId) =>
        renderResult(id, service.delete(todoId))(_ =>
          Json.obj("deleted" -> Json.True, "id" -> todoId.value.toString.asJson)
        )

  private def renderResult[A](id: Json, result: Result[F, A])(encode: A => Json): F[Json] =
    Monad[F].map(result):
      case Right(value) =>
        successResponse(id, toolResult(encode(value).noSpaces, isError = false))
      case Left(error) =>
        successResponse(id, toolResult(Json.obj("error" -> error.message.asJson).noSpaces, isError = true))

object McpDispatcher:

  def apply[F[_]: Monad](service: TodoService[F]): McpDispatcher[F] =
    new McpDispatcher[F](service)

  private val initializeResult: Json = Json.obj(
    "protocolVersion" -> "2025-03-26".asJson,
    "capabilities" -> Json.obj("tools" -> Json.obj()),
    "serverInfo" -> Json.obj("name" -> "todo-service".asJson, "version" -> "0.1.0".asJson)
  )

  private val toolDefinitions: Json = Json.arr(
    toolSchema(
      "todo_create",
      "Create a new todo item.",
      Json.obj(
        "type" -> "object".asJson,
        "required" -> Json.arr("title".asJson),
        "properties" -> Json.obj(
          "title" -> Json.obj("type" -> "string".asJson),
          "description" -> Json.obj("type" -> "string".asJson),
          "dueAt" -> Json.obj("type" -> "string".asJson, "format" -> "date-time".asJson)
        )
      )
    ),
    toolSchema(
      "todo_get",
      "Fetch a single todo item by UUID.",
      Json.obj(
        "type" -> "object".asJson,
        "required" -> Json.arr("id".asJson),
        "properties" -> Json.obj("id" -> Json.obj("type" -> "string".asJson, "format" -> "uuid".asJson))
      )
    ),
    toolSchema(
      "todo_list",
      "List todos with optional status, search query, deadline, and pagination filters.",
      Json.obj(
        "type" -> "object".asJson,
        "properties" -> Json.obj(
          "status" -> Json
            .obj("type" -> "string".asJson, "enum" -> Json.arr("pending".asJson, "in_progress".asJson, "done".asJson)),
          "q" -> Json.obj("type" -> "string".asJson),
          "dueBefore" -> Json.obj("type" -> "string".asJson, "format" -> "date-time".asJson),
          "limit" -> Json.obj("type" -> "integer".asJson),
          "offset" -> Json.obj("type" -> "integer".asJson)
        )
      )
    ),
    toolSchema(
      "todo_update",
      "Patch an existing todo item's title, description, status, or dueAt.",
      Json.obj(
        "type" -> "object".asJson,
        "required" -> Json.arr("id".asJson),
        "properties" -> Json.obj(
          "id" -> Json.obj("type" -> "string".asJson, "format" -> "uuid".asJson),
          "title" -> Json.obj("type" -> "string".asJson),
          "description" -> Json.obj("type" -> Json.arr("string".asJson, "null".asJson)),
          "status" -> Json.obj("type" -> "string".asJson),
          "dueAt" -> Json.obj("type" -> Json.arr("string".asJson, "null".asJson))
        )
      )
    ),
    toolSchema(
      "todo_delete",
      "Delete a todo item by UUID.",
      Json.obj(
        "type" -> "object".asJson,
        "required" -> Json.arr("id".asJson),
        "properties" -> Json.obj("id" -> Json.obj("type" -> "string".asJson, "format" -> "uuid".asJson))
      )
    )
  )

  private def toolSchema(name: String, description: String, inputSchema: Json): Json =
    Json.obj("name" -> name.asJson, "description" -> description.asJson, "inputSchema" -> inputSchema)

  private def successResponse(id: Json, result: Json): Json =
    Json.obj("jsonrpc" -> "2.0".asJson, "id" -> id, "result" -> result)

  private def errorResponse(id: Json, code: Int, message: String): Json =
    Json.obj(
      "jsonrpc" -> "2.0".asJson,
      "id" -> id,
      "error" -> Json.obj("code" -> code.asJson, "message" -> message.asJson)
    )

  private def toolResult(text: String, isError: Boolean): Json =
    Json.obj(
      "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> text.asJson)),
      "isError" -> isError.asJson
    )

  private def parseTodoId(args: HCursor): Either[String, TodoId] =
    args
      .get[String]("id")
      .left
      .map(_.message)
      .flatMap(raw => TodoId.fromString(raw).toRight("id must be a valid UUID"))

  private def parseStatus(raw: String): Either[String, TodoStatus] =
    raw.trim.toLowerCase.replace('-', '_') match
      case "pending"            => Right(TodoStatus.Pending)
      case "in_progress"        => Right(TodoStatus.InProgress)
      case "done" | "completed" => Right(TodoStatus.Done)
      case other                => Left(s"unknown status '$other'")

  private def patchField[A: Decoder](c: HCursor, name: String): Decoder.Result[Option[Option[A]]] =
    val field = c.downField(name)
    if field.succeeded then field.as[Option[A]].map(Some(_))
    else Right(None)

  private def encodeStatus(status: TodoStatus): String = status match
    case TodoStatus.Pending    => "pending"
    case TodoStatus.InProgress => "in_progress"
    case TodoStatus.Done       => "done"

  private def encodeTodo(todo: Todo): Json = Json.obj(
    "id" -> todo.id.value.toString.asJson,
    "title" -> todo.title.asJson,
    "description" -> todo.description.asJson,
    "status" -> encodeStatus(todo.status).asJson,
    "dueAt" -> todo.dueAt.asJson,
    "createdAt" -> todo.createdAt.asJson,
    "updatedAt" -> todo.updatedAt.asJson
  )

  private def encodePage(page: Page[Todo]): Json = Json.obj(
    "items" -> page.items.map(encodeTodo).asJson,
    "total" -> page.total.asJson,
    "limit" -> page.limit.asJson,
    "offset" -> page.offset.asJson
  )
