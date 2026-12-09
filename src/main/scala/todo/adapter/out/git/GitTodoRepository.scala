package todo.adapter.out.git

import cats.effect.Async
import cats.effect.std.Mutex
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.UUID
import scala.jdk.CollectionConverters.*
import todo.application.port.out.TodoRepository
import todo.domain.*

/** Outbound adapter that persists each [[Todo]] as a Markdown file inside a Git repository and records every mutation
  * (`insert`, `replace`, `delete`) as a real Git commit.
  *
  * Every read parses the current working tree; commit history acts as a native audit log (`git log`) and rollback
  * mechanism (`git revert`) without touching a single line of `todo.domain` or `todo.application`.
  */
final class GitTodoRepository[F[_]: Async] private (
    repoDir: Path,
    lock: Mutex[F]
) extends TodoRepository[F]:

  import GitTodoRepository.*

  private val todosDir: Path = repoDir.resolve("todos")

  private def fileFor(id: TodoId): Path =
    todosDir.resolve(s"${id.value}.md")

  def insert(todo: Todo): F[Todo] =
    lock.lock.surround:
      Async[F].blocking:
        val path = fileFor(todo.id)
        if Files.exists(path) then
          throw new IllegalStateException(s"todo '${todo.id.value}' already exists in git repository")
        Files.createDirectories(todosDir)
        Files.writeString(path, renderMarkdown(todo), StandardCharsets.UTF_8)
        runGit(repoDir, "add", relativePath(todo.id))
        runGit(repoDir, "commit", "-m", s"todo(create): ${sanitizeCommitSubject(todo.title)} [${todo.id.value}]")
        todo

  def find(id: TodoId): F[Option[Todo]] =
    lock.lock.surround:
      Async[F].blocking:
        val path = fileFor(id)
        if !Files.exists(path) then None
        else Some(parseMarkdown(Files.readString(path, StandardCharsets.UTF_8)))

  def list(filter: TodoFilter, limit: Int, offset: Int): F[List[Todo]] =
    loadAll.map: todos =>
      todos
        .filter(matches(filter))
        .sortBy(todo => (-todo.createdAt.toEpochMilli, todo.id.value.toString))
        .slice(offset, offset + limit)

  def count(filter: TodoFilter): F[Long] =
    loadAll.map(_.count(matches(filter)).toLong)

  def replace(todo: Todo): F[Option[Todo]] =
    lock.lock.surround:
      Async[F].blocking:
        val path = fileFor(todo.id)
        if !Files.exists(path) then None
        else
          Files.writeString(path, renderMarkdown(todo), StandardCharsets.UTF_8)
          runGit(repoDir, "add", relativePath(todo.id))
          if hasStagedChanges(repoDir) then
            runGit(repoDir, "commit", "-m", s"todo(update): ${sanitizeCommitSubject(todo.title)} [${todo.id.value}]")
          Some(todo)

  def delete(id: TodoId): F[Boolean] =
    lock.lock.surround:
      Async[F].blocking:
        val path = fileFor(id)
        if !Files.exists(path) then false
        else
          runGit(repoDir, "rm", "-f", relativePath(id))
          runGit(repoDir, "commit", "-m", s"todo(delete): ${id.value}")
          true

  private def loadAll: F[List[Todo]] =
    lock.lock.surround:
      Async[F].blocking:
        if !Files.exists(todosDir) then Nil
        else
          val stream = Files.list(todosDir)
          try
            stream
              .iterator()
              .asScala
              .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".md"))
              .map(p => parseMarkdown(Files.readString(p, StandardCharsets.UTF_8)))
              .toList
          finally stream.close()

object GitTodoRepository:

  /** Opens (or initializes) a Git repository at `repoDir` and returns a [[TodoRepository]] backed by it. */
  def open[F[_]: Async](repoDir: Path): F[TodoRepository[F]] =
    for
      lock <- Mutex[F]
      _ <- Async[F].blocking(ensureInitialized(repoDir))
    yield new GitTodoRepository[F](repoDir, lock)

  private def relativePath(id: TodoId): String = s"todos/${id.value}.md"

  private def ensureInitialized(repoDir: Path): Unit =
    Files.createDirectories(repoDir.resolve("todos"))
    if !Files.exists(repoDir.resolve(".git")) then
      runGit(repoDir, "init")
      runGit(repoDir, "config", "user.name", "todo-service")
      runGit(repoDir, "config", "user.email", "todo-service@local")
      runGit(repoDir, "config", "commit.gpgsign", "false")

  private def hasStagedChanges(repoDir: Path): Boolean =
    val process = new ProcessBuilder("git", "diff", "--cached", "--quiet")
      .directory(repoDir.toFile)
      .start()
    process.waitFor() != 0

  private def runGit(repoDir: Path, args: String*): String =
    val command = ("git" +: args).asJava
    val process = new ProcessBuilder(command)
      .directory(repoDir.toFile)
      .redirectErrorStream(true)
      .start()
    val output = new String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    val exitCode = process.waitFor()
    if exitCode != 0 then throw new RuntimeException(s"git ${args.mkString(" ")} failed (exit $exitCode): $output")
    output

  private def sanitizeCommitSubject(raw: String): String =
    val singleLine = raw.replaceAll("\\s+", " ").trim
    if singleLine.length <= 50 then singleLine else singleLine.take(47) + "..."

  private def encodeStatus(status: TodoStatus): String = status match
    case TodoStatus.Pending    => "pending"
    case TodoStatus.InProgress => "in_progress"
    case TodoStatus.Done       => "done"

  private def decodeStatus(raw: String): TodoStatus = raw match
    case "pending"     => TodoStatus.Pending
    case "in_progress" => TodoStatus.InProgress
    case "done"        => TodoStatus.Done
    case other         => throw new IllegalArgumentException(s"corrupt todo status in git file: '$other'")

  private def escapeLine(value: String): String =
    value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")

  private def unescapeLine(value: String): String =
    val sb = new StringBuilder(value.length)
    var i = 0
    while i < value.length do
      if value.charAt(i) == '\\' && i + 1 < value.length then
        value.charAt(i + 1) match
          case 'n'  => sb.append('\n'); i += 2
          case 'r'  => sb.append('\r'); i += 2
          case '\\' => sb.append('\\'); i += 2
          case c    => sb.append('\\').append(c); i += 2
      else
        sb.append(value.charAt(i))
        i += 1
    sb.toString

  private[git] def renderMarkdown(todo: Todo): String =
    val header = List(
      "---",
      s"id: ${todo.id.value}",
      s"title: ${escapeLine(todo.title)}",
      s"status: ${encodeStatus(todo.status)}",
      s"due_at: ${todo.dueAt.map(_.toString).getOrElse("")}",
      s"created_at: ${todo.createdAt}",
      s"updated_at: ${todo.updatedAt}",
      "---"
    ).mkString("\n")
    todo.description match
      case None       => header + "\n"
      case Some(body) => header + "\n" + body + "\n"

  private[git] def parseMarkdown(content: String): Todo =
    val lines = content.split("\n", -1).toList
    lines match
      case "---" :: rest =>
        val (headerLines, afterHeader) = rest.span(_ != "---")
        if afterHeader.isEmpty then throw new IllegalArgumentException("missing closing frontmatter delimiter")
        val fields = headerLines
          .flatMap: line =>
            val idx = line.indexOf(':')
            if idx < 0 then None
            else Some(line.substring(0, idx).trim -> line.substring(idx + 1).stripPrefix(" "))
          .toMap
        val bodyLines = afterHeader.tail
        val rawBody =
          if bodyLines.nonEmpty && bodyLines.last.isEmpty then bodyLines.dropRight(1).mkString("\n")
          else bodyLines.mkString("\n")
        val description = if rawBody.isEmpty then None else Some(rawBody)
        Todo(
          id = TodoId(UUID.fromString(fields("id"))),
          title = unescapeLine(fields("title")),
          description = description,
          status = decodeStatus(fields("status")),
          dueAt = fields.get("due_at").filter(_.nonEmpty).map(Instant.parse),
          createdAt = Instant.parse(fields("created_at")),
          updatedAt = Instant.parse(fields("updated_at"))
        )
      case _ =>
        throw new IllegalArgumentException("missing opening frontmatter delimiter")

  private def matches(filter: TodoFilter)(todo: Todo): Boolean =
    filter.status.forall(_ == todo.status) &&
      filter.dueBefore.forall(due => todo.dueAt.exists(!_.isAfter(due))) &&
      filter.search
        .map(_.trim.toLowerCase)
        .filter(_.nonEmpty)
        .forall: needle =>
          todo.title.toLowerCase.contains(needle) ||
            todo.description.exists(_.toLowerCase.contains(needle))
