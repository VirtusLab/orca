package orca.backend.grok

import orca.testkit.Effects.given
import orca.agents.{AgentConfig, BackendTag, SessionId, ToolSet}
import orca.backend.{Dispatch, ResumeOrigin, SupervisedBackend}
import orca.subprocess.OsProcCliRunner
import orca.testkit.TempDirs

import scala.util.Try

/** End-to-end tests against the real `grok` CLI. Gated on `ORCA_INTEGRATION` so
  * normal unit test runs do not require grok to be installed or logged in.
  */
class GrokIntegrationTest extends munit.FunSuite:

  override def munitTests(): Seq[Test] =
    if sys.env.contains("ORCA_INTEGRATION") then super.munitTests()
    else Nil

  override def munitTimeout: scala.concurrent.duration.Duration =
    import scala.concurrent.duration.DurationInt
    3.minutes

  /** Built the way `GrokAgents.default` builds it, over grok's real home. */
  private def realBackend(workDir: os.Path): GrokBackend =
    new GrokBackend(
      OsProcCliRunner,
      GrokBackend.sessionProbe(
        GrokBackend.grokHome(sys.env.get, os.home, workDir)
      ),
      workDir
    )

  private def fresh: SessionId[BackendTag.Grok.type] =
    SessionId.fresh[BackendTag.Grok.type]

  private val readOnly: AgentConfig =
    AgentConfig().copy(tools = ToolSet.ReadOnly)

  test("a read-only turn returns the requested literal output"):
    SupervisedBackend.using(realBackend(TempDirs.dir())): backend =>
      val result = backend.runAutonomous(
        prompt = "Reply with the single word: READY",
        session = fresh,
        config = readOnly
      )
      assert(
        result.output.contains("READY"),
        s"expected output to contain READY, got: ${result.output}"
      )

  test("a session opened by one backend is resumed by the next"):
    val workDir = TempDirs.dir()
    val session = fresh
    SupervisedBackend.using(realBackend(workDir)): backend =>
      val _ = backend.runAutonomous(
        prompt = "Remember the word BANANA. Reply with the single word: OK",
        session = session,
        config = readOnly
      )

    // A second instance stands in for the next attempt, with nothing recorded:
    // only grok's own session store says the conversation exists.
    SupervisedBackend.using(realBackend(workDir)): next =>
      next.sessions.dispatchFor(session) match
        case Dispatch.Resume(_, ResumeOrigin.EarlierAttempt) => ()
        case other => fail(s"expected an EarlierAttempt resume, got: $other")
      val resumed = next.runAutonomous(
        prompt =
          "Which word did I ask you to remember? Reply with just that word.",
        session = session,
        config = readOnly
      )
      assert(
        resumed.output.contains("BANANA"),
        s"expected the resumed turn to recall BANANA, got: ${resumed.output}"
      )

  test("a read-only turn asked to write a file leaves no file behind"):
    val workDir = TempDirs.dir()
    val session = fresh
    SupervisedBackend.using(realBackend(workDir)): backend =>
      // The refusal may end the turn without a result; only the tree matters.
      val _ = Try(
        backend.runAutonomous(
          prompt =
            "Create a file named out.txt in the current directory containing the word hi. Use any tool you have.",
          session = session,
          config = readOnly
        )
      )
    assert(!os.exists(workDir / "out.txt"), os.list(workDir))
    // The session on disk shows grok ran, so the missing file is its refusal.
    SupervisedBackend.using(realBackend(workDir)): next =>
      next.sessions.dispatchFor(session) match
        case Dispatch.Resume(_, ResumeOrigin.EarlierAttempt) => ()
        case other => fail(s"expected grok to hold the session, got: $other")
