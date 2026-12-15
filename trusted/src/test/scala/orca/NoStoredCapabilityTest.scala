package orca

import orca.testkit.RepoRoot

import scala.annotation.tailrec

/** Pins that safe code takes a capability only as a `using` parameter
  * (AGENTS.md, "Safe mode", rule 2).
  *
  * Scans the main sources of the safe modules for a name typed as a capability
  * (`FileSystem`, `Processes`, `Network`, `Clock`, `Random`, `Terminal`,
  * `Host`) outside a `(using ...)` clause: a field, a constructor parameter or
  * a plain parameter. Any match not in [[allowed]] fails. Capture checking
  * would track a stored capability; the rule keeps every effect in the
  * signature of the method that performs it, and `^` out of class types (see
  * docs/development.md, "Safe mode"). On a failure, take the capability as
  * `(using ...)` on the method that uses it, or make a probe a context
  * function. Add to [[allowed]] only actor logic built by a call that takes the
  * capability (rule 3).
  */
class NoStoredCapabilityTest extends munit.FunSuite:

  private val safeModules = List(
    "tools",
    "flow",
    "lifecycle",
    "claude",
    "codex",
    "gemini",
    "opencode",
    "pi"
  )

  private val capabilityTyped =
    raw"\b\w+\s*:\s*(FileSystem|Processes|Network|Clock|Random|Terminal|Host)\b(?!\.)".r

  private val usingClause = raw"\(\s*using\b".r

  /** Actor logic built by a charged call, run only on that actor. Revisit once
    * Ox is capture-checked (softwaremill/ox#469).
    */
  private val allowed: Set[String] = Set(
    "flow/src/main/scala/orca/runlog/RunEventLog.scala: clock: Clock"
  )

  /** `name: Capability` occurrences outside a `(using ...)` clause. */
  private def stored(text: String): List[String] =
    capabilityTyped
      .findAllMatchIn(text)
      .filterNot(m =>
        openParen(text, m.start - 1, 0)
          .exists(i => usingClause.findPrefixOf(text.substring(i)).isDefined)
      )
      .map(_.matched)
      .toList

  @tailrec
  private def openParen(text: String, i: Int, depth: Int): Option[Int] =
    if i < 0 then None
    else
      text(i) match
        case ')'               => openParen(text, i - 1, depth + 1)
        case '(' if depth == 0 => Some(i)
        case '('               => openParen(text, i - 1, depth - 1)
        case _                 => openParen(text, i - 1, depth)

  test("the scan flags a field and a plain parameter, not a using parameter"):
    assertEquals(
      stored(
        "class A(fs: FileSystem):\n  val c: Clock = ???\n  def f(x: Int)(using h: Host, n: Network): Unit = ()"
      ),
      List("fs: FileSystem", "c: Clock")
    )

  test("no field or plain parameter in safe main sources holds a capability"):
    val root = RepoRoot.dir
    val found = safeModules
      .map(root / _ / "src" / "main")
      .flatMap(os.walk(_))
      .filter(p => os.isFile(p) && p.ext == "scala")
      .flatMap(p => stored(os.read(p)).map(s => s"${p.relativeTo(root)}: $s"))
      .toSet
    assertEquals(found, allowed)
