package todo.adapter.in.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.{Decoder, Encoder}
import io.circe.generic.semiauto.deriveEncoder
import java.time.Instant
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.dsl.Http4sDsl
import todo.application.port.in.CodebaseSyncService
import todo.domain.*

/** HTTP edge for syncing codebase `// TODO(...)` comments into live todos: `POST /api/todos/sync-comments`. */
final class CodebaseSyncRoutes[F[_]: Async](service: CodebaseSyncService[F]) extends Http4sDsl[F]:

  import CodebaseSyncRoutes.given

  val routes: HttpRoutes[F] = HttpRoutes.of[F]:
    case req @ POST -> Root / "api" / "todos" / "sync-comments" =>
      sync(req)

  private def sync(req: Request[F]): F[Response[F]] =
    req
      .attemptAs[SyncCommentsRequest]
      .value
      .flatMap:
        case Left(failure) =>
          BadRequest(ErrorView.of("invalid_json", failure.message))
        case Right(body) =>
          val comments = body.comments.map(c => SourceTodoComment(c.file, c.line, c.title, c.dueAt))
          Async[F].flatMap(service.sync(comments)):
            case Left(error)   => errorResponse(error)
            case Right(report) =>
              val view = CodebaseSyncReportView.from(report)
              if body.failOnOverdue && report.hasOverdue then Conflict(view)
              else Ok(view)

  private def errorResponse(error: TodoError): F[Response[F]] = error match
    case TodoError.NotFound(_)   => NotFound(ErrorView.of("not_found", error.message))
    case TodoError.Invalid(f, r) => BadRequest(ErrorView.of("invalid_request", r, Some(f)))

final case class SourceTodoCommentRequest(
    file: String,
    line: Int,
    title: String,
    dueAt: Option[Instant] = None
)

final case class SyncCommentsRequest(
    comments: List[SourceTodoCommentRequest],
    failOnOverdue: Boolean = false
)

object SyncCommentsRequest:

  private given Decoder[SourceTodoCommentRequest] = Decoder.instance: c =>
    for
      file <- c.get[String]("file")
      line <- c.get[Int]("line")
      title <- c.get[String]("title")
      dueAt <- c.get[Option[Instant]]("dueAt")
    yield SourceTodoCommentRequest(file, line, title, dueAt)

  given Decoder[SyncCommentsRequest] = Decoder.instance: c =>
    for
      comments <- c.get[List[SourceTodoCommentRequest]]("comments")
      failOnOverdue <- c.getOrElse[Boolean]("failOnOverdue")(false)
    yield SyncCommentsRequest(comments, failOnOverdue)

final case class CodebaseSyncReportView(
    created: List[TodoView],
    updated: List[TodoView],
    resolved: List[TodoView],
    overdue: List[TodoView]
)

object CodebaseSyncReportView:
  given Encoder[CodebaseSyncReportView] = deriveEncoder

  def from(report: CodebaseSyncReport): CodebaseSyncReportView =
    CodebaseSyncReportView(
      created = report.created.map(TodoView.from),
      updated = report.updated.map(TodoView.from),
      resolved = report.resolved.map(TodoView.from),
      overdue = report.overdue.map(TodoView.from)
    )

object CodebaseSyncRoutes:

  given Decoder[SyncCommentsRequest] = SyncCommentsRequest.given_Decoder_SyncCommentsRequest

  def apply[F[_]: Async](service: CodebaseSyncService[F]): CodebaseSyncRoutes[F] =
    new CodebaseSyncRoutes[F](service)
