package orca

import orca.testkit.RepoRoot

/** Pins which files use `@assumeSafe`, safe mode's escape hatch.
  *
  * Code marked `@assumeSafe` is not checked, so the files using it are the
  * trusted base: reviewed, not checked. The test scans every module's main
  * sources plus `flows/` and `examples/` (not test sources), and the files
  * using it must equal [[allowed]] exactly. A new use outside the list fails:
  * review it, then add the file. A listed file that stops using it fails too:
  * remove it, so the list stays current.
  */
class AssumeSafeScopeTest extends munit.FunSuite:

  // The annotation, possibly after others on its line, or its import; not a
  // mention in a comment.
  private val use =
    raw"(?m)^\s*(@[\w.]+(\([^)\n]*\))?\s+)*@(scala\.)?(caps\.)?assumeSafe\b|\bimport\s+(scala\.)?caps\.(assumeSafe\b|\{[^}]*\bassumeSafe\b)".r

  /** The capabilities and the facades over libraries safe code can't reference.
    */
  private val allowed: Set[String] = Set(
    "trusted/src/main/scala/orca/concurrency/concurrency.scala",
    "trusted/src/main/scala/orca/concurrency/Ref.scala",
    "trusted/src/main/scala/orca/effect/Clock.scala",
    "trusted/src/main/scala/orca/effect/FileSystem.scala",
    "trusted/src/main/scala/orca/effect/Host.scala",
    "trusted/src/main/scala/orca/effect/Network.scala",
    "trusted/src/main/scala/orca/effect/Processes.scala",
    "trusted/src/main/scala/orca/effect/Random.scala",
    "trusted/src/main/scala/orca/effect/Terminal.scala",
    "trusted/src/main/scala/orca/json/JsonCodec.scala",
    "trusted/src/main/scala/orca/json/JsonData.scala",
    "trusted/src/main/scala/orca/json/JsonSchemas.scala",
    "trusted/src/main/scala/orca/mcp/mcp.scala",
    "trusted/src/main/scala/orca/logging/Logger.scala",
    "trusted/src/main/scala/orca/prelude.scala"
  )

  /** Every module's main sources, plus the flow scripts and examples. */
  private def sourceRoots(root: os.Path): List[os.Path] =
    os.list(root)
      .map(_ / "src" / "main")
      .filter(os.isDir)
      .toList ++ List(root / "flows", root / "examples")

  test("the pattern matches every spelling of the annotation and its import"):
    val spellings = List(
      "@assumeSafe object X",
      "  @caps.assumeSafe final class X",
      "@scala.caps.assumeSafe object X",
      "@deprecated(\"x\") @caps.assumeSafe class X",
      "import caps.assumeSafe",
      "import scala.caps.assumeSafe",
      "import caps.{SharedCapability, assumeSafe as trusted}"
    )
    assertEquals(spellings.filterNot(use.findFirstIn(_).isDefined), Nil)

  test("@assumeSafe appears only in the allowed trusted files"):
    val root = RepoRoot.dir
    val users = sourceRoots(root)
      .flatMap(os.walk(_))
      .filter(p => os.isFile(p) && (p.ext == "scala" || p.ext == "sc"))
      .filter(p => use.findFirstIn(os.read(p)).isDefined)
      .map(_.relativeTo(root).toString)
      .toSet
    assertEquals(users, allowed)
