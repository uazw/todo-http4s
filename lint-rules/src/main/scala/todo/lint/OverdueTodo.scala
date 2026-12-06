package todo.lint

import java.time.{Instant, LocalDate, ZoneOffset}
import scala.meta.*
import scala.util.Try
import scalafix.lint.LintSeverity
import scalafix.v1.*

/** Fails the build whenever a dated `// TODO(YYYY-MM-DD): ...` or `// TODO(YYYY-MM-DDTHH:MM:SSZ): ...` comment in Scala
  * source is past its deadline.
  */
class OverdueTodo extends SyntacticRule("OverdueTodo"):
  override def fix(using doc: SyntacticDocument): Patch =
    OverdueTodo
      .violations(doc.tokens, Instant.now())
      .map: violation =>
        Patch.lint(
          Diagnostic(
            violation.id,
            violation.message,
            violation.position,
            severity = LintSeverity.Error
          )
        )
      .asPatch

object OverdueTodo:

  final case class Violation(id: String, message: String, position: Position)

  // Matches `TODO(2026-01-31): summary` or `TODO(2026-01-31T09:00:00Z): summary`.
  // Requiring the token inside parens to start with 4 digits keeps `TODO(alice): ...` untouched.
  private val DatedTodoPattern =
    """(?i)\bTODO\(\s*(\d{4}[^)\s]*)\s*\)\s*:?\s*(.*)""".r

  def parseDeadline(raw: String): Option[Instant] =
    Try(Instant.parse(raw)).toOption.orElse:
      Try(LocalDate.parse(raw).atStartOfDay(ZoneOffset.UTC).toInstant).toOption

  def violations(tokens: Tokens, now: Instant): List[Violation] =
    tokens.toList
      .collect:
        case comment: Token.Comment => comment
      .flatMap: comment =>
        comment.value.linesIterator.toList.flatMap: line =>
          DatedTodoPattern
            .findFirstMatchIn(line)
            .toList
            .flatMap: matched =>
              val rawDeadline = matched.group(1).trim
              val summary = matched.group(2).trim
              val label = if summary.nonEmpty then s"'$summary'" else "untitled TODO"
              parseDeadline(rawDeadline) match
                case None =>
                  List(
                    Violation(
                      "invalidDeadline",
                      s"TODO deadline '$rawDeadline' is not a valid ISO-8601 date (YYYY-MM-DD) or instant.",
                      comment.pos
                    )
                  )
                case Some(deadline) if !deadline.isAfter(now) =>
                  List(
                    Violation(
                      "overdue",
                      s"overdue $label (due $rawDeadline) — resolve the TODO or update its deadline.",
                      comment.pos
                    )
                  )
                case Some(_) => Nil
