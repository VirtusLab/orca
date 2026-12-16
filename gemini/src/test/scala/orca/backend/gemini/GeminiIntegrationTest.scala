package orca.backend.gemini

import orca.testkit.Effects.given
import orca.agents.{
  AutoApprove,
  BackendTag,
  AgentConfig,
  Model,
  SessionId,
  WireSessionId
}
import orca.backend.SupervisedBackend
import orca.subprocess.OsProcCliRunner
import orca.testkit.{Effects, TempDirs}

/** End-to-end tests against the real `gemini` CLI. Gated on the
  * `ORCA_INTEGRATION` environment variable so `sbt test` without the flag
  * behaves like a pure unit suite. Requires `gemini` to be installed and
  * authenticated on the host (e.g. `GEMINI_API_KEY` or an OAuth login).
  *
  * The tests use [[AutoApprove.All]] (i.e. `--approval-mode yolo`) so a
  * headless turn that touches tools doesn't block on an approval prompt no one
  * can answer.
  */
class GeminiIntegrationTest extends munit.FunSuite:

  override def munitTests(): Seq[Test] =
    if sys.env.contains("ORCA_INTEGRATION") then super.munitTests()
    else Nil

  override def munitTimeout: scala.concurrent.duration.Duration =
    import scala.concurrent.duration.DurationInt
    3.minutes

  private def withBackend(body: ox.Ox ?=> GeminiBackend => Unit): Unit =
    SupervisedBackend.using(
      new GeminiBackend(
        OsProcCliRunner,
        workDir = TempDirs.dir()
      )
    )(body)

  // A cheap, widely-available model; override via ORCA_GEMINI_MODEL.
  private val model: Model =
    Model(sys.env.getOrElse("ORCA_GEMINI_MODEL", "gemini-2.5-flash"))

  private val unsandboxed: AgentConfig =
    AgentConfig().copy(autoApprove = AutoApprove.All, model = Some(model))

  private def fresh = SessionId.fresh[BackendTag.Gemini.type]

  test("headless prompt returns the requested literal output"):
    withBackend: backend =>
      val result = backend.runAutonomous(
        prompt =
          "Reply with the single word: READY. Reply with that word and nothing else.",
        session = fresh,
        config = unsandboxed
      )
      assert(
        result.output.toUpperCase.contains("READY"),
        s"expected output to contain READY, got: ${result.output}"
      )
      assert(WireSessionId.value(result.wireId).nonEmpty)

  test("a resumed call carries conversational context across turns"):
    withBackend: backend =>
      val session = fresh
      val _ = backend.runAutonomous(
        prompt = "Remember the number 42. Reply with the single word: stored.",
        session = session,
        config = unsandboxed
      )
      val second = backend.runAutonomous(
        prompt =
          "What number did I ask you to remember? Reply with just the number.",
        session = session,
        config = unsandboxed
      )
      assert(
        second.output.contains("42"),
        s"expected the resumed turn to recall 42, got: ${second.output}"
      )

  test(
    "prompts over the argv size limit reach gemini on fresh and resumed turns"
  ):
    // Linux caps one argv string at 131072 bytes (MAX_ARG_STRLEN). One number
    // sits before the filler and one after, so a reply naming both proves the
    // whole prompt arrived; the resumed turn uses new numbers.
    val argvLimit = 131072
    val filler =
      "This filler paragraph about quarterly maintenance schedules is padding. " * 2000
    def oversized(first: Int, second: Int): String =
      val prompt =
        s"Remember the number $first.\n\n$filler\n\nAlso remember the number $second. " +
          "Reply with both numbers, separated by a space, and nothing else."
      assert(prompt.getBytes("UTF-8").length > argvLimit)
      prompt
    def assertBoth(output: String, first: Int, second: Int): Unit =
      assert(
        output.contains(first.toString) && output.contains(second.toString),
        s"expected $first and $second, got: $output"
      )
    withBackend: backend =>
      val session = fresh
      val freshTurn = backend.runAutonomous(
        prompt = oversized(first = 4127, second = 8361),
        session = session,
        config = unsandboxed
      )
      assertBoth(freshTurn.output, first = 4127, second = 8361)
      val resumedTurn = backend.runAutonomous(
        prompt = oversized(first = 5309, second = 7243),
        session = session,
        config = unsandboxed
      )
      assertBoth(resumedTurn.output, first = 5309, second = 7243)
