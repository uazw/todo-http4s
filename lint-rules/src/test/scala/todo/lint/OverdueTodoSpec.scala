package todo.lint

import java.time.Instant
import scala.meta.*

class OverdueTodoSpec extends munit.FunSuite:

  private val now = Instant.parse("2026-06-15T12:00:00Z")

  private def check(source: String): List[OverdueTodo.Violation] =
    given Dialect = dialects.Scala3
    val tokens = source.tokenize.get
    OverdueTodo.violations(tokens, now)

  test("allows future dated TODO comments"):
    val src =
      """// TODO(2026-12-31): migrate legacy endpoint
        |val x = 1
        |""".stripMargin
    assertEquals(check(src), Nil)

  test("rejects overdue YYYY-MM-DD TODO comments"):
    val src =
      """// TODO(2026-06-01): remove temporary workaround
        |val x = 1
        |""".stripMargin
    val found = check(src)
    assertEquals(found.map(_.id), List("overdue"))
    assert(found.head.message.contains("remove temporary workaround"))

  test("rejects overdue ISO-8601 instant TODO comments"):
    val src =
      """/* TODO(2026-06-15T11:59:59Z): rotate API key */
        |val x = 1
        |""".stripMargin
    assertEquals(check(src).map(_.id), List("overdue"))

  test("allows future ISO-8601 instant TODO comments"):
    val src =
      """// TODO(2026-06-15T12:00:01Z): rotate API key
        |val x = 1
        |""".stripMargin
    assertEquals(check(src), Nil)

  test("rejects malformed date-like deadlines"):
    val src =
      """// TODO(2026-99-40): impossible date
        |val x = 1
        |""".stripMargin
    assertEquals(check(src).map(_.id), List("invalidDeadline"))

  test("ignores plain TODOs and owner-tagged TODO comments"):
    val src =
      """// TODO: refactor later
        |// TODO(alice): clean this up
        |val x = "TODO(2020-01-01): inside a string literal"
        |""".stripMargin
    assertEquals(check(src), Nil)
