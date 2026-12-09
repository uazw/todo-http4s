package todo.boot

import com.typesafe.config.{Config, ConfigFactory}
import scala.concurrent.duration.*
import scala.util.Try
import todo.domain.EntropyPolicy

final case class HttpConfig(host: String, port: Int)

final case class DatabaseConfig(
    host: String,
    port: Int,
    name: String,
    user: String,
    password: String,
    poolSize: Int,
    connectionTimeout: FiniteDuration
):
  def jdbcUrl: String = s"jdbc:postgresql://$host:$port/$name"

final case class EntropyConfig(
    enabled: Boolean = false,
    interval: FiniteDuration = 1.minute,
    policy: EntropyPolicy = EntropyPolicy.Default,
    enforceWipDebtCeiling: Boolean = false
)

final case class AppConfig(
    http: HttpConfig,
    database: DatabaseConfig,
    migrateOnStart: Boolean,
    entropy: EntropyConfig = EntropyConfig()
)

/** Reads `application.conf` (which itself layers env vars on top of defaults).
  *
  * Failures come back as a `Left` with a human-readable message instead of exploding inside `IOApp`, so a typo in an
  * env var is one clear log line rather than a stack trace.
  */
object AppConfig:

  def load(): Either[String, AppConfig] =
    Try(ConfigFactory.load()).toEither.left
      .map(throwable => s"could not read configuration: ${throwable.getMessage}")
      .flatMap(load)

  def load(config: Config): Either[String, AppConfig] =
    for
      _ <- section(config, "todo") // fail fast, with a message that names the section
      http <- http(config)
      database <- database(config)
      migrate <- bool(config, "todo.migrate-on-start")
      entropy <- entropy(config)
    yield AppConfig(http, database, migrate, entropy)

  private def section(config: Config, path: String): Either[String, Config] =
    Try(config.getConfig(path)).toEither.left.map(_ => s"missing configuration section '$path'")

  private def string(config: Config, path: String): Either[String, String] =
    Try(config.getString(path)).toEither.left.map(_ => s"'$path' must be a string")

  private def int(config: Config, path: String, min: Int, max: Int): Either[String, Int] =
    Try(config.getInt(path)).toEither.left
      .map(_ => s"'$path' must be an integer")
      .flatMap(value =>
        Either.cond(value >= min && value <= max, value, s"'$path' must be between $min and $max (got $value)")
      )

  private def bool(config: Config, path: String): Either[String, Boolean] =
    Try(config.getBoolean(path)).toEither.left.map(_ => s"'$path' must be a boolean")

  private def http(config: Config): Either[String, HttpConfig] =
    for
      _ <- section(config, "todo.http")
      host <- string(config, "todo.http.host")
      port <- int(config, "todo.http.port", 1, 65535)
    yield HttpConfig(host, port)

  private def database(config: Config): Either[String, DatabaseConfig] =
    for
      _ <- section(config, "todo.database")
      host <- string(config, "todo.database.host")
      port <- int(config, "todo.database.port", 1, 65535)
      name <- string(config, "todo.database.name")
      user <- string(config, "todo.database.user")
      password <- string(config, "todo.database.password")
      poolSize <- int(config, "todo.database.pool-size", 1, 64)
      timeoutMillis <- Try(config.getDuration("todo.database.connection-timeout").toMillis).toEither.left
        .map(_ => "'todo.database.connection-timeout' must be a duration, e.g. 5s")
    yield DatabaseConfig(host, port, name, user, password, poolSize, timeoutMillis.millis)

  private def entropy(config: Config): Either[String, EntropyConfig] =
    if !config.hasPath("todo.entropy") then Right(EntropyConfig())
    else
      for
        enabled <- bool(config, "todo.entropy.enabled")
        intervalMillis <- Try(config.getDuration("todo.entropy.interval").toMillis).toEither.left
          .map(_ => "'todo.entropy.interval' must be a duration, e.g. 1m")
        _ <- Either.cond(intervalMillis > 0L, (), "'todo.entropy.interval' must be positive")
        bankruptcyDays <- int(config, "todo.entropy.bankruptcy-after-days", 1, 3650)
        mitosisHours <- int(config, "todo.entropy.mitosis-after-hours", 1, 8760)
        wipCeiling <- int(config, "todo.entropy.wip-debt-ceiling", 1, 1000)
        enforceCeiling <- bool(config, "todo.entropy.enforce-wip-debt-ceiling")
      yield EntropyConfig(
        enabled = enabled,
        interval = intervalMillis.millis,
        policy = EntropyPolicy(bankruptcyDays, mitosisHours, wipCeiling),
        enforceWipDebtCeiling = enforceCeiling
      )
