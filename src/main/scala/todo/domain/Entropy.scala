package todo.domain

import java.time.{Duration, Instant}

/** Tunable constants for the thermodynamic procrastination physics engine. */
final case class EntropyPolicy(
    bankruptcyAfterDays: Int = 30,
    mitosisAfterHours: Int = 24,
    wipDebtCeiling: Int = 3
)

object EntropyPolicy:
  val Default: EntropyPolicy = EntropyPolicy()

/** Qualitative decay state of a todo item based on age and deadline proximity. */
enum DecayStage:
  case Fresh, Aging, Urgent, Overdue, Critical, Bankrupt

/** Physics telemetry for a single todo item at a given instant. */
final case class TodoTelemetry(
    todo: Todo,
    mass: Double,
    stage: DecayStage,
    overdueSeconds: Long,
    eligibleForMitosis: Boolean,
    eligibleForBankruptcy: Boolean
)

/** System-wide thermodynamic snapshot of the todo list. */
final case class EntropySnapshot(
    evaluatedAt: Instant,
    totalMass: Double,
    overdueCount: Int,
    wipDebtExceeded: Boolean,
    items: List[TodoTelemetry]
)

/** Side effects produced by a single entropy tick. */
final case class EntropyTickReport(
    evaluatedAt: Instant,
    bankrupted: List[Todo],
    spawnedMitosis: List[Todo],
    overdueCount: Int,
    wipDebtExceeded: Boolean
)

/** Pure procrastination physics: gravitational mass, overdue mitosis, and todo bankruptcy. */
object Entropy:

  val BankruptcyPrefix: String = "[BANKRUPT] "
  private val MitosisMarkerPrefix: String = "[mitosis-of:"

  def mitosisMarker(parentId: TodoId): String =
    s"$MitosisMarkerPrefix${parentId.value}]"

  def isMitosisChild(todo: Todo): Boolean =
    todo.description.exists(_.contains(MitosisMarkerPrefix))

  def isBankrupt(todo: Todo): Boolean =
    todo.title.startsWith(BankruptcyPrefix)

  def bankruptTitle(original: String): String =
    val prefixed = s"$BankruptcyPrefix$original"
    if prefixed.length <= Validation.MaxTitleLength then prefixed
    else prefixed.take(Validation.MaxTitleLength)

  def planMitosis(parent: Todo, now: Instant): CreateTodo =
    val rawTitle = s"Resolve overdue: ${parent.title}"
    val title =
      if rawTitle.length <= Validation.MaxTitleLength then rawTitle
      else rawTitle.take(Validation.MaxTitleLength)
    val description =
      s"${mitosisMarker(parent.id)} Spawned automatically because '${parent.title}' missed its deadline."
    CreateTodo(title = title, description = Some(description), dueAt = Some(now.plusSeconds(86_400L)))

  def validatePolicy(policy: EntropyPolicy): Either[TodoError, EntropyPolicy] =
    for
      _ <- Either.cond(policy.bankruptcyAfterDays >= 1, (), TodoError.Invalid("bankruptcyAfterDays", "must be >= 1"))
      _ <- Either.cond(policy.mitosisAfterHours >= 1, (), TodoError.Invalid("mitosisAfterHours", "must be >= 1"))
      _ <- Either.cond(policy.wipDebtCeiling >= 1, (), TodoError.Invalid("wipDebtCeiling", "must be >= 1"))
    yield policy

  def telemetryFor(
      todo: Todo,
      now: Instant,
      policy: EntropyPolicy,
      alreadySplit: Boolean
  ): TodoTelemetry =
    if todo.status == TodoStatus.Done then
      val stage = if isBankrupt(todo) then DecayStage.Bankrupt else DecayStage.Fresh
      TodoTelemetry(
        todo,
        mass = 0.0,
        stage = stage,
        overdueSeconds = 0L,
        eligibleForMitosis = false,
        eligibleForBankruptcy = false
      )
    else
      val ageSeconds = math.max(0L, Duration.between(todo.createdAt, now).getSeconds)
      val idleSeconds = math.max(0L, Duration.between(todo.updatedAt, now).getSeconds)
      val ageDays = ageSeconds.toDouble / 86_400.0
      val overdueSeconds = todo.dueAt.map(due => math.max(0L, Duration.between(due, now).getSeconds)).getOrElse(0L)
      val secondsUntilDue = todo.dueAt.map(due => Duration.between(now, due).getSeconds)

      val urgencyBonus = secondsUntilDue match
        case None                        => 0.0
        case Some(rem) if rem <= 0L      => 10.0 + (overdueSeconds.toDouble / 3600.0) * 0.5
        case Some(rem) if rem <= 86_400L =>
          val closeness = 1.0 - (rem.toDouble / 86_400.0)
          5.0 * closeness
        case Some(_) => 0.0

      val mass = round2(1.0 + ageDays * 0.1 + urgencyBonus)

      val bankruptcyThresholdSec = policy.bankruptcyAfterDays.toLong * 86_400L
      val mitosisThresholdSec = policy.mitosisAfterHours.toLong * 3600L

      val eligibleBankruptcy = !isBankrupt(todo) && idleSeconds >= bankruptcyThresholdSec
      val eligibleMitosis =
        !eligibleBankruptcy && !isMitosisChild(todo) && !alreadySplit && overdueSeconds >= mitosisThresholdSec

      val stage =
        if eligibleBankruptcy then DecayStage.Bankrupt
        else if overdueSeconds >= mitosisThresholdSec then DecayStage.Critical
        else if overdueSeconds > 0L then DecayStage.Overdue
        else if secondsUntilDue.exists(rem => rem > 0L && rem <= 86_400L) then DecayStage.Urgent
        else if ageDays >= 7.0 then DecayStage.Aging
        else DecayStage.Fresh

      TodoTelemetry(
        todo = todo,
        mass = mass,
        stage = stage,
        overdueSeconds = overdueSeconds,
        eligibleForMitosis = eligibleMitosis,
        eligibleForBankruptcy = eligibleBankruptcy
      )

  def evaluate(todos: List[Todo], now: Instant, policy: EntropyPolicy): EntropySnapshot =
    val existingDescriptions = todos.flatMap(_.description)
    val telemetry = todos
      .map: todo =>
        val marker = mitosisMarker(todo.id)
        val alreadySplit = existingDescriptions.exists(_.contains(marker))
        telemetryFor(todo, now, policy, alreadySplit)
      .sortBy(t => (-t.mass, -t.overdueSeconds, t.todo.id.value.toString))

    val overdueCount = telemetry.count(_.overdueSeconds > 0L)
    val totalMass = round2(telemetry.map(_.mass).sum)
    EntropySnapshot(
      evaluatedAt = now,
      totalMass = totalMass,
      overdueCount = overdueCount,
      wipDebtExceeded = overdueCount >= policy.wipDebtCeiling,
      items = telemetry
    )

  private def round2(value: Double): Double =
    math.rint(value * 100.0) / 100.0
