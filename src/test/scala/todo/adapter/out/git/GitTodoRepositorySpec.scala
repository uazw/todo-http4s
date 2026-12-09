package todo.adapter.out.git

import cats.effect.{IO, Resource}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.UUID
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import todo.application.port.out.TodoRepository
import todo.domain.*

class GitTodoRepositorySpec extends CatsEffectSuite:

  private val base = Instant.parse("2026-05-01T10:00:00Z")

  private def tempRepo: Resource[IO, (Path, TodoRepository[IO])] =
    Resource
      .make(IO.blocking(Files.createTempDirectory("git-todo-repo-")))(dir => IO.blocking(deleteRecursively(dir)))
      .evalMap(dir => GitTodoRepository.open[IO](dir).map(dir -> _))

  private def deleteRecursively(root: Path): Unit =
    if Files.exists(root) then
      val stream = Files.walk(root)
      try stream.iterator().asScala.toList.reverse.foreach(Files.deleteIfExists)
      finally stream.close()

  private def gitLogSubjects(dir: Path): IO[List[String]] =
    IO.blocking:
      val proc = new ProcessBuilder("git", "log", "--format=%s")
        .directory(dir.toFile)
        .redirectErrorStream(true)
        .start()
      val out = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
      val code = proc.waitFor()
      if code != 0 then Nil
      else out.linesIterator.map(_.trim).filter(_.nonEmpty).toList

  private def sample(title: String, description: Option[String] = None, offsetSec: Long = 0): Todo =
    Todo(
      id = TodoId(UUID.randomUUID()),
      title = title,
      description = description,
      status = TodoStatus.Pending,
      dueAt = Some(base.plusSeconds(3600 + offsetSec)),
      createdAt = base.plusSeconds(offsetSec),
      updatedAt = base.plusSeconds(offsetSec)
    )

  test("insert, find, replace, and delete persist Markdown files and record a Git commit per mutation"):
    tempRepo.use: (dir, repo) =>
      val item = sample("ship hexagonal demo", Some("line 1\nline 2"))
      val updated = item.copy(title = "shipped!", status = TodoStatus.Done, updatedAt = base.plusSeconds(60))
      for
        _ <- repo.insert(item)
        loaded <- repo.find(item.id)
        replaced <- repo.replace(updated)
        afterReplace <- repo.find(item.id)
        removed <- repo.delete(item.id)
        afterDelete <- repo.find(item.id)
        commits <- gitLogSubjects(dir)
      yield
        assertEquals(loaded, Some(item))
        assertEquals(replaced, Some(updated))
        assertEquals(afterReplace, Some(updated))
        assertEquals(removed, true)
        assertEquals(afterDelete, None)
        assertEquals(commits.length, 3)
        assert(commits(0).startsWith("todo(delete):"))
        assert(commits(1).startsWith("todo(update): shipped!"))
        assert(commits(2).startsWith("todo(create): ship hexagonal demo"))

  test("list filters, searches, counts, and pages identically to other repositories"):
    tempRepo.use: (_, repo) =>
      val a = sample("buy coffee", Some("espresso beans"), offsetSec = 1)
      val b = sample("buy tea", None, offsetSec = 2).copy(status = TodoStatus.Done)
      val c = sample("walk dog", None, offsetSec = 3)
      for
        _ <- repo.insert(a)
        _ <- repo.insert(b)
        _ <- repo.insert(c)
        all <- repo.list(TodoFilter.all, limit = 2, offset = 0)
        done <- repo.list(TodoFilter(status = Some(TodoStatus.Done)), limit = 10, offset = 0)
        search <- repo.list(TodoFilter(search = Some("BUY")), limit = 10, offset = 0)
        total <- repo.count(TodoFilter.all)
      yield
        assertEquals(all.map(_.title), List("walk dog", "buy tea"))
        assertEquals(done.map(_.title), List("buy tea"))
        assertEquals(search.map(_.title), List("buy tea", "buy coffee"))
        assertEquals(total, 3L)
