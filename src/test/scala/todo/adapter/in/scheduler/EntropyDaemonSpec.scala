package todo.adapter.in.scheduler

import cats.effect.{IO, Ref}
import munit.CatsEffectSuite
import scala.concurrent.duration.*
import todo.TestStack
import todo.domain.EntropyPolicy

class EntropyDaemonSpec extends CatsEffectSuite:

  test("EntropyDaemon ticks on the configured interval and cancels cleanly on release"):
    for
      stack <- TestStack.create()
      ticks <- Ref.of[IO, Int](0)
      count <- EntropyDaemon
        .resource[IO](stack.entropyService, EntropyPolicy.Default, 20.millis, _ => ticks.update(_ + 1))
        .use(_ => IO.sleep(75.millis) *> ticks.get)
    yield assert(count >= 2, s"expected at least 2 daemon ticks, got $count")
