package todo.adapter.in.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.{Decoder, DecodingFailure, Encoder}
import io.circe.generic.semiauto.deriveEncoder
import java.time.Instant
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.dsl.Http4sDsl
import todo.application.port.in.SimulationService
import todo.domain.*

/** HTTP edge for the parallel-universe simulator: `POST /api/todos/simulate`. */
final class SimulationRoutes[F[_]: Async](service: SimulationService[F]) extends Http4sDsl[F]:

  import SimulationRoutes.given

  val routes: HttpRoutes[F] = HttpRoutes.of[F]:
    case req @ POST -> Root / "api" / "todos" / "simulate" =>
      simulate(req)

  private def simulate(req: Request[F]): F[Response[F]] =
    req
      .attemptAs[SimulateRequest]
      .value
      .flatMap:
        case Left(failure) =>
          BadRequest(ErrorView.of("invalid_json", failure.message))
        case Right(body) =>
          SimulateRequest.toDomain(body) match
            case Left(error)  => errorResponse(error)
            case Right(steps) =>
              Async[F].flatMap(service.simulate(steps)):
                case Left(error)   => errorResponse(error)
                case Right(report) => Ok(SimulationReportView.from(report))

  private def errorResponse(error: TodoError): F[Response[F]] = error match
    case TodoError.NotFound(_)   => NotFound(ErrorView.of("not_found", error.message))
    case TodoError.Invalid(f, r) => BadRequest(ErrorView.of("invalid_request", r, Some(f)))

final case class SimulateRequest(steps: List[SimulateStepRequest])

enum SimulateStepRequest:
  case Create(input: CreateTodoRequest)
  case Update(id: String, patch: PatchTodoRequest)
  case Delete(id: String)
  case AdvanceClock(seconds: Long)
  case JumpTo(at: Instant)

object SimulateRequest:

  private given Decoder[SimulateStepRequest] = Decoder.instance: c =>
    c.get[String]("op")
      .flatMap:
        case "create" =>
          c.as[CreateTodoRequest].map(SimulateStepRequest.Create.apply)
        case "update" =>
          for
            id <- c.get[String]("id")
            patch <- c.as[PatchTodoRequest]
          yield SimulateStepRequest.Update(id, patch)
        case "delete" =>
          c.get[String]("id").map(SimulateStepRequest.Delete.apply)
        case "advance_clock" =>
          c.get[Long]("seconds").map(SimulateStepRequest.AdvanceClock.apply)
        case "jump_to" =>
          c.get[Instant]("at").map(SimulateStepRequest.JumpTo.apply)
        case other =>
          Left(
            DecodingFailure(
              s"unsupported op '$other' (expected one of: create, update, delete, advance_clock, jump_to)",
              c.history
            )
          )

  given Decoder[SimulateRequest] = Decoder.instance: c =>
    c.get[List[SimulateStepRequest]]("steps").map(SimulateRequest.apply)

  def toDomain(request: SimulateRequest): Either[TodoError, List[SimulationStep]] =
    request.steps.zipWithIndex.traverse: (step, idx) =>
      step match
        case SimulateStepRequest.Create(input) =>
          Right(SimulationStep.Create(CreateTodoRequest.toDomain(input)))
        case SimulateStepRequest.Update(rawId, patch) =>
          for
            id <- parseId(rawId, s"steps[$idx].id")
            domainPatch <- PatchTodoRequest.toDomain(patch)
          yield SimulationStep.Update(id, domainPatch)
        case SimulateStepRequest.Delete(rawId) =>
          parseId(rawId, s"steps[$idx].id").map(SimulationStep.Delete.apply)
        case SimulateStepRequest.AdvanceClock(seconds) =>
          Right(SimulationStep.AdvanceClock(seconds))
        case SimulateStepRequest.JumpTo(at) =>
          Right(SimulationStep.JumpTo(at))

  private def parseId(raw: String, field: String): Either[TodoError, TodoId] =
    TodoId.fromString(raw).toRight(TodoError.Invalid(field, "must be a UUID"))

final case class TodoChangeView(before: TodoView, after: TodoView)

object TodoChangeView:
  given Encoder[TodoChangeView] = deriveEncoder

  def from(change: TodoChange): TodoChangeView =
    TodoChangeView(TodoView.from(change.before), TodoView.from(change.after))

final case class SimulationDiffView(
    added: List[TodoView],
    updated: List[TodoChangeView],
    removed: List[TodoView]
)

object SimulationDiffView:
  given Encoder[SimulationDiffView] = deriveEncoder

  def from(diff: SimulationDiff): SimulationDiffView =
    SimulationDiffView(
      added = diff.added.map(TodoView.from),
      updated = diff.updated.map(TodoChangeView.from),
      removed = diff.removed.map(TodoView.from)
    )

final case class SimulationStepTraceView(
    index: Int,
    timestamp: Instant,
    kind: String,
    todo: Option[TodoView] = None,
    id: Option[String] = None,
    from: Option[Instant] = None,
    to: Option[Instant] = None,
    error: Option[ErrorView] = None
)

object SimulationStepTraceView:
  given Encoder[SimulationStepTraceView] = deriveEncoder

  def from(trace: SimulationStepTrace): SimulationStepTraceView = trace.outcome match
    case SimulationStepOutcome.Created(todo) =>
      SimulationStepTraceView(trace.index, trace.timestamp, "created", todo = Some(TodoView.from(todo)))
    case SimulationStepOutcome.Updated(todo) =>
      SimulationStepTraceView(trace.index, trace.timestamp, "updated", todo = Some(TodoView.from(todo)))
    case SimulationStepOutcome.Deleted(id) =>
      SimulationStepTraceView(trace.index, trace.timestamp, "deleted", id = Some(id.value.toString))
    case SimulationStepOutcome.ClockChanged(from, to) =>
      SimulationStepTraceView(trace.index, trace.timestamp, "clock_changed", from = Some(from), to = Some(to))
    case SimulationStepOutcome.Failed(error) =>
      val view = error match
        case TodoError.NotFound(_)   => ErrorView.of("not_found", error.message)
        case TodoError.Invalid(f, r) => ErrorView.of("invalid_request", r, Some(f))
      SimulationStepTraceView(trace.index, trace.timestamp, "failed", error = Some(view))

final case class SimulationReportView(
    initialTime: Instant,
    finalTime: Instant,
    steps: List[SimulationStepTraceView],
    diff: SimulationDiffView,
    finalTodos: List[TodoView]
)

object SimulationReportView:
  given Encoder[SimulationReportView] = deriveEncoder

  def from(report: SimulationReport): SimulationReportView =
    SimulationReportView(
      initialTime = report.initialTime,
      finalTime = report.finalTime,
      steps = report.steps.map(SimulationStepTraceView.from),
      diff = SimulationDiffView.from(report.diff),
      finalTodos = report.finalTodos.map(TodoView.from)
    )

object SimulationRoutes:

  given Decoder[SimulateRequest] = SimulateRequest.given_Decoder_SimulateRequest

  def apply[F[_]: Async](service: SimulationService[F]): SimulationRoutes[F] =
    new SimulationRoutes[F](service)
