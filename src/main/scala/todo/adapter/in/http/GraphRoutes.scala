package todo.adapter.in.http

import cats.effect.Async
import io.circe.Encoder
import io.circe.generic.semiauto.deriveEncoder
import java.time.Instant
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.`Content-Type`
import todo.application.port.in.TodoGraphService
import todo.domain.*

/** HTTP edge for the dependency-DAG scheduler and Mermaid visualizer:
  *   - `GET /api/todos/next`
  *   - `GET /api/todos/graph` (JSON by default, or `text/plain` Mermaid with `?format=mermaid`)
  *   - `GET /graph` (live Mermaid HTML viewer)
  */
final class GraphRoutes[F[_]: Async](service: TodoGraphService[F]) extends Http4sDsl[F]:

  val routes: HttpRoutes[F] = HttpRoutes.of[F]:
    case GET -> Root / "api" / "todos" / "next" =>
      Async[F].flatMap(service.recommendNext):
        case Left(error)      => errorResponse(error)
        case Right(None)      => NoContent()
        case Right(Some(rec)) => Ok(NextTaskView.from(rec))

    case req @ GET -> Root / "api" / "todos" / "graph" =>
      val asMermaid = req.uri.query.params.get("format").exists(_.equalsIgnoreCase("mermaid"))
      Async[F].flatMap(service.graph):
        case Left(error)    => errorResponse(error)
        case Right(summary) =>
          if asMermaid then Ok(summary.mermaid, `Content-Type`(MediaType.text.plain))
          else Ok(TodoGraphView.from(summary))

    case req @ GET -> Root / "graph" =>
      StaticFile.fromResource[F]("/graph-ui/index.html", Some(req)).getOrElseF(NotFound())

  private def errorResponse(error: TodoError): F[Response[F]] = error match
    case TodoError.NotFound(_)   => NotFound(ErrorView.of("not_found", error.message))
    case TodoError.Invalid(f, r) => BadRequest(ErrorView.of("invalid_request", r, Some(f)))

final case class NextTaskView(
    todo: TodoView,
    criticalPath: List[TodoView],
    criticalPathMinutes: Int,
    unblocksCount: Int,
    effectiveDueAt: Option[Instant],
    reason: String
)

object NextTaskView:
  given Encoder[NextTaskView] = deriveEncoder

  def from(rec: NextTaskRecommendation): NextTaskView =
    NextTaskView(
      todo = TodoView.from(rec.todo),
      criticalPath = rec.criticalPath.map(TodoView.from),
      criticalPathMinutes = rec.criticalPathMinutes,
      unblocksCount = rec.unblocksCount,
      effectiveDueAt = rec.effectiveDueAt,
      reason = rec.reason
    )

final case class TodoGraphView(
    mermaid: String,
    criticalPath: List[TodoView],
    actionable: List[TodoView],
    topologicalOrder: List[TodoView]
)

object TodoGraphView:
  given Encoder[TodoGraphView] = deriveEncoder

  def from(summary: TodoGraphSummary): TodoGraphView =
    TodoGraphView(
      mermaid = summary.mermaid,
      criticalPath = summary.criticalPath.map(TodoView.from),
      actionable = summary.actionable.map(TodoView.from),
      topologicalOrder = summary.topologicalOrder.map(TodoView.from)
    )

object GraphRoutes:

  def apply[F[_]: Async](service: TodoGraphService[F]): GraphRoutes[F] =
    new GraphRoutes[F](service)
