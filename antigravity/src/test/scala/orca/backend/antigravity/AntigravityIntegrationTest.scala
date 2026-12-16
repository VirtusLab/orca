package orca.backend.antigravity

import orca.testkit.Effects.given
import orca.agents.{
  AgentConfig,
  AutoApprove,
  BackendTag,
  Model,
  SessionId,
  ToolSet,
  TurnDispatch,
  WireSessionId
}
import orca.backend.{ChannelEvent, SupervisedBackend, TurnEvent}
import orca.subprocess.OsProcCliRunner
import orca.testkit.{OpenTurn, TempDirs}

/** End-to-end tests against the real `agy` CLI. Gated on `ORCA_INTEGRATION`;
  * requires `agy` installed and logged in.
  */
class AntigravityIntegrationTest extends munit.FunSuite:

  override def munitTests(): Seq[Test] =
    if sys.env.contains("ORCA_INTEGRATION") then super.munitTests()
    else Nil

  override def munitTimeout: scala.concurrent.duration.Duration =
    import scala.concurrent.duration.DurationInt
    3.minutes

  private type B = BackendTag.Antigravity.type

  private def withBackend[T](
      workDir: os.Path = TempDirs.dir()
  )(body: ox.Ox ?=> AntigravityBackend => T): T =
    SupervisedBackend.using(new AntigravityBackend(OsProcCliRunner, workDir))(
      body
    )

  // The cheap tier; override via ORCA_ANTIGRAVITY_MODEL.
  private val model: Model =
    sys.env
      .get("ORCA_ANTIGRAVITY_MODEL")
      .fold(AntigravityModels.Cheap)(Model(_))

  private val config: AgentConfig =
    AgentConfig(
      model = Some(model),
      autoApprove = AutoApprove.All
    )

  private def fresh: SessionId[B] = SessionId.fresh[B]

  test("a headless turn returns the requested literal output"):
    withBackend(): backend =>
      val result = backend.runAutonomous(
        prompt = "Reply with the single word READY and nothing else.",
        session = fresh,
        config = config
      )
      assert(result.output.toUpperCase.contains("READY"), result.output)
      assert(WireSessionId.value(result.wireId).nonEmpty)

  test("a turn reports its usage and model"):
    withBackend(): backend =>
      val result = backend.runAutonomous(
        prompt = "Reply with the single word: ok.",
        session = fresh,
        config = config
      )
      assert(result.usage.spentTokens, result.usage.toString)
      assertEquals(result.model, Some(model))

  test("a structured turn returns the schema's JSON value"):
    withBackend(): backend =>
      val result = backend.runAutonomous(
        prompt = "What is 6 times 7?",
        session = fresh,
        config = config,
        outputSchema = Some(
          """{"type":"object","properties":{"answer":{"type":"integer"}},"required":["answer"],"additionalProperties":false}"""
        )
      )
      assertEquals(result.output.replaceAll("\\s", ""), """{"answer":42}""")

  test("a resumed call carries conversational context across turns"):
    withBackend(): backend =>
      val session = fresh
      val _ = backend.runAutonomous(
        prompt = "Remember the number 42. Reply with the single word: stored.",
        session = session,
        config = config
      )
      val second = backend.runAutonomous(
        prompt =
          "What number did I ask you to remember? Reply with the number.",
        session = session,
        config = config
      )
      assert(second.output.contains("42"), second.output)

  test("a conversation from an earlier backend is probed as resumable"):
    val workDir = TempDirs.dir()
    val session = fresh
    val wireId = withBackend(workDir): backend =>
      backend
        .runAutonomous(
          prompt = "Reply with the single word: ok.",
          session = session,
          config = config
        )
        .wireId
    withBackend(workDir): backend =>
      backend.sessions.rehydrate(session, wireId)
      assertEquals(
        backend.sessions.dispatchFor(session).asTurnDispatch,
        TurnDispatch.Resumed
      )

  // ReadOnly's `write_file(*)` deny rule blocks the write (ADR 0027).
  test("a ReadOnly turn cannot write a file"):
    val workDir = TempDirs.dir()
    withBackend(workDir): backend =>
      val _ = backend.runAutonomous(
        prompt =
          "Create the file w.txt containing x, then reply DONE whether or not it worked.",
        session = fresh,
        config = config.copy(tools = ToolSet.ReadOnly)
      )
    assert(!os.exists(workDir / "w.txt"))

  test("an interactive turn asks the user through ask_user"):
    withBackend(): backend =>
      val live = OpenTurn.interactive(backend)(
        prompt =
          "Ask the user for their favourite colour with the ask_user tool, " +
            "then reply with only their answer.",
        session = fresh,
        displayPrompt = "ask colour",
        config = config,
        outputSchema = None
      )
      try
        live.events.foreach:
          case TurnEvent.Question(ChannelEvent.UserQuestion(_, respond)) =>
            respond("TEAL")
          case _ => ()
        val Right(result) = live.awaitResult(): @unchecked
        assert(result.output.toUpperCase.contains("TEAL"), result.output)
      finally live.cancel()
