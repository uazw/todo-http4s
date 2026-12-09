package todo.adapter.in.scheduler

import cats.effect.{Resource, Temporal}
import cats.effect.syntax.spawn.*
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration
import todo.application.port.in.EntropyService
import todo.domain.{EntropyPolicy, EntropyTickReport}

/** Inbound scheduler adapter that drives [[EntropyService.tick]] on a background Cats Effect fiber.
  *
  * Expressing the daemon as a `Resource` guarantees clean cancellation on application shutdown without naming a
  * concrete effect type.
  */
object EntropyDaemon:

  def resource[F[_]: Temporal](
      service: EntropyService[F],
      policy: EntropyPolicy,
      interval: FiniteDuration,
      onTick: EntropyTickReport => F[Unit]
  ): Resource[F, Unit] =
    val loop: F[Unit] =
      (Temporal[F].sleep(interval) *> runOnce(service, policy, onTick)).foreverM
    loop.background.void

  private def runOnce[F[_]: Temporal](
      service: EntropyService[F],
      policy: EntropyPolicy,
      onTick: EntropyTickReport => F[Unit]
  ): F[Unit] =
    Temporal[F].flatMap(service.tick(policy)):
      case Right(report) => onTick(report)
      case Left(_)       => Temporal[F].unit
