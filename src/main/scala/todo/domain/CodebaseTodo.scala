package todo.domain

import java.time.{Instant, LocalDate, ZoneOffset}
import scala.util.Try

/** A `// TODO(...)` comment extracted from a source file. */
final case class SourceTodoComment(
    file: String,
    line: Int,
    title: String,
    dueAt: Option[Instant]
)

/** Outcome of syncing a set of source comments into the todo store. */
final case class CodebaseSyncReport(
    created: List[Todo],
    updated: List[Todo],
    resolved: List[Todo],
    overdue: List[Todo]
):
  def hasOverdue: Boolean = overdue.nonEmpty

/** Pure marker encoding and source-comment parser shared across adapters. */
object CodebaseTodo:

  private val MarkerPrefix = "[code-todo:"
  private val MarkerPattern = """^\[code-todo:(.+):(\d+)\]$""".r
  private val CommentLinePattern = """(?i)//\s*TODO(?:\(\s*([^)]+)\s*\))?\s*:\s*(.+)$""".r

  def marker(file: String, line: Int): String =
    s"$MarkerPrefix$file:$line]"

  def parseMarker(description: Option[String]): Option[(String, Int)] =
    description.flatMap: text =>
      text.trim match
        case MarkerPattern(file, rawLine) => rawLine.toIntOption.map(file -> _)
        case _                            => None

  def parseDeadline(raw: String): Option[Instant] =
    val trimmed = raw.trim
    Try(Instant.parse(trimmed)).toOption.orElse:
      Try(LocalDate.parse(trimmed).atStartOfDay(ZoneOffset.UTC).toInstant).toOption

  /** Extracts `// TODO: ...` and `// TODO(YYYY-MM-DD): ...` comments from source text. */
  def parseSource(file: String, source: String): List[SourceTodoComment] =
    source.linesIterator.zipWithIndex.toList.flatMap: (lineText, zeroIndex) =>
      CommentLinePattern
        .findFirstMatchIn(lineText)
        .flatMap: matched =>
          val rawTag = Option(matched.group(1)).map(_.trim).filter(_.nonEmpty)
          val title = matched.group(2).trim
          if title.isEmpty then None
          else Some(SourceTodoComment(file, zeroIndex + 1, title, rawTag.flatMap(parseDeadline)))
