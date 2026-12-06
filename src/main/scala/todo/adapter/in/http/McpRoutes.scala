package todo.adapter.in.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.Json
import org.http4s.*
import org.http4s.circe.*
import org.http4s.dsl.Http4sDsl
import todo.adapter.in.mcp.McpDispatcher

/** HTTP transport for the inbound MCP JSON-RPC 2.0 server (`POST /mcp`). */
final class McpRoutes[F[_]: Async](dispatcher: McpDispatcher[F]) extends Http4sDsl[F]:

  val routes: HttpRoutes[F] = HttpRoutes.of[F]:
    case req @ POST -> Root / "mcp" =>
      req
        .attemptAs[Json]
        .value
        .flatMap:
          case Left(failure) =>
            BadRequest(
              Json.obj(
                "jsonrpc" -> Json.fromString("2.0"),
                "id" -> Json.Null,
                "error" -> Json.obj("code" -> Json.fromInt(-32700), "message" -> Json.fromString(failure.message))
              )
            )
          case Right(payload) =>
            dispatcher.handle(payload).flatMap(Ok(_))

object McpRoutes:

  def apply[F[_]: Async](dispatcher: McpDispatcher[F]): McpRoutes[F] =
    new McpRoutes[F](dispatcher)
