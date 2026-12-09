package todo.adapter.in.http

import cats.effect.Async
import cats.syntax.all.*
import io.circe.{Decoder, Encoder}
import io.circe.generic.semiauto.deriveEncoder
import java.time.Instant
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.dsl.Http4sDsl
import todo.application.port.in.EntropyService
import todo.domain.*

/** HTTP edge for inspecting and ticking thermodynamic procrastination physics:
  *   - `GET /api/todos/entropy`
  *   - `POST /api/todos/entropy/tick`
  */
final class EntropyRoutes[F[_]: Async](service: EntropyService[F], defaultPolicy: EntropyPolicy = EntropyPolicy.Default)
    extends Http4sDsl[F]:

  import EntropyRoutes.given

  val routes: HttpRoutes[F] = HttpRoutes.of[F]:
    case GET -> Root / "api" / "todos" / "entropy" =>
      Async[F].flatMap(service.inspect(defaultPolicy)):
        case Left(error)     => errorResponse(error)
        case Right(snapshot) => Ok(EntropySnapshotView.from(snapshot))

    case req @ POST -> Root / "api" / "todos" / "entropy" / "tick" =>
      tick(req)

  private def tick(req: Request[F]): F[Response[F]] =
    req.bodyText.compile.string.flatMap: raw =>
      if raw.trim.isEmpty then runTick(defaultPolicy)
      else
        io.circe.parser.decode[EntropyPolicyOverride](raw) match
          case Left(failure) => BadRequest(ErrorView.of("invalid_json", failure.getMessage))
          case Right(over)   =>
            val policy = EntropyPolicy(
              bankruptcyAfterDays = over.bankruptcyAfterDays.getOrElse(defaultPolicy.bankruptcyAfterDays),
              mitosisAfterHours = over.mitosisAfterHours.getOrElse(defaultPolicy.mitosisAfterHours),
              wipDebtCeiling = over.wipDebtCeiling.getOrElse(defaultPolicy.wipDebtCeiling)
            )
            runTick(policy)

  private def runTick(policy: EntropyPolicy): F[Response[F]] =
    Async[F].flatMap(service.tick(policy)):
      case Left(error)   => errorResponse(error)
      case Right(report) => Ok(EntropyTickReportView.from(report))

  private def errorResponse(error: TodoError): F[Response[F]] = error match
    case TodoError.NotFound(_)   => NotFound(ErrorView.of("not_found", error.message))
    case TodoError.Invalid(f, r) => BadRequest(ErrorView.of("invalid_request", r, Some(f)))

final case class EntropyPolicyOverride(
    bankruptcyAfterDays: Option[Int] = None,
    mitosisAfterHours: Option[Int] = None,
    wipDebtCeiling: Option[Int] = None
)

object EntropyPolicyOverride:
  given Decoder[EntropyPolicyOverride] = Decoder.instance: c =>
    for
      bankruptcy <- c.get[Option[Int]]("bankruptcyAfterDays")
      mitosis <- c.get[Option[Int]]("mitosisAfterHours")
      ceiling <- c.get[Option[Int]]("wipDebtCeiling")
    yield EntropyPolicyOverride(bankruptcy, mitosis, ceiling)

final case class TodoTelemetryView(
    todo: TodoView,
    mass: Double,
    stage: String,
    overdueSeconds: Long,
    eligibleForMitosis: Boolean,
    eligibleForBankruptcy: Boolean
)

object TodoTelemetryView:
  given Encoder[TodoTelemetryView] = deriveEncoder

  def from(t: TodoTelemetry): TodoTelemetryView =
    TodoTelemetryView(
      todo = TodoView.from(t.todo),
      mass = t.mass,
      stage = t.stage.toString.toLowerCase,
      overdueSeconds = t.overdueSeconds,
      eligibleForMitosis = t.eligibleForMitosis,
      eligibleForBankruptcy = t.eligibleForBankruptcy
    )

final case class EntropySnapshotView(
    evaluatedAt: Instant,
    totalMass: Double,
    overdueCount: Int,
    wipDebtExceeded: Boolean,
    items: List[TodoTelemetryView]
)

object EntropySnapshotView:
  given Encoder[EntropySnapshotView] = deriveEncoder

  def from(s: EntropySnapshot): EntropySnapshotView =
    EntropySnapshotView(
      evaluatedAt = s.evaluatedAt,
      totalMass = s.totalMass,
      overdueCount = s.overdueCount,
      wipDebtExceeded = s.wipDebtExceeded,
      items = s.items.map(TodoTelemetryView.from)
    )

final case class EntropyTickReportView(
    evaluatedAt: Instant,
    bankrupted: List[TodoView],
    spawnedMitosis: List[TodoView],
    overdueCount: Int,
    wipDebtExceeded: Boolean
)

object EntropyTickReportView:
  given Encoder[EntropyTickReportView] = deriveEncoder

  def from(r: EntropyTickReport): EntropyTickReportView =
    EntropyTickReportView(
      evaluatedAt = r.evaluatedAt,
      bankrupted = r.bankrupted.map(TodoView.from),
      spawnedMitosis = r.spawnedMitosis.map(TodoView.from),
      overdueCount = r.overdueCount,
      wipDebtExceeded = r.wipDebtExceeded
    )

object EntropyRoutes:

  given Decoder[EntropyPolicyOverride] = EntropyPolicyOverride.given_Decoder_EntropyPolicyOverride

  def apply[F[_]: Async](
      service: EntropyService[F],
      defaultPolicy: EntropyPolicy = EntropyPolicy.Default
  ): EntropyRoutes[F] =
    new EntropyRoutes[F](service, defaultPolicy)
