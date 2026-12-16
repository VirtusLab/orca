package orca.backend.antigravity

import orca.testkit.Effects.given
import orca.backend.SupervisedBackend
import orca.agents.{
  AgentConfig,
  AntigravityAgent,
  DefaultPrompts,
  Effort,
  Model
}
import orca.backend.AgentWiring
import orca.events.OrcaListener
import orca.subprocess.{FakePipedCliProcess, SpawnStubCliRunner}
import orca.testkit.TestAgent
import ox.discard
import orca.backend.antigravity.AntigravityAgents.low

class AntigravityAgentsTest extends munit.FunSuite:

  // LLM `run` is gated on `InStage`; mint the token for the suite.
  private given orca.InStage = orca.InStage.unsafe

  private def successfulProcess(): FakePipedCliProcess =
    val p = new FakePipedCliProcess()
    p.enqueueStdout(
      """{"event":"result","result":{"conversation_id":"c","status":"SUCCESS","response":"ok"}}"""
    )
    p.closeStdout()
    p.closeStderr()
    p.sendSigInt()
    p

  private def argv(run: AntigravityAgent => Unit): Seq[String] =
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    SupervisedBackend.using(new AntigravityBackend(runner, os.pwd)): backend =>
      run(
        TestAgent(
          backend,
          config = AgentConfig(model = Some(AntigravityModels.Default))
        )
      )
    runner.calls.head

  test("the default factory pins gemini-4-hydrogen"):
    val wiring = AgentWiring(
      events = OrcaListener.noop,
      interaction = TestAgent.UnusedInteraction,
      workDir = os.pwd,
      prompts = DefaultPrompts
    )
    assertEquals(
      AntigravityAgents.default(wiring).config.model,
      Some(Model("gemini-4-hydrogen"))
    )

  test("the configured model reaches --model"):
    val args = argv(agent => agent.run("q").discard)
    assert(args.containsSlice(Seq("--model", "gemini-4-hydrogen")), args)

  test("low opts the model down to gemini-4-hydrogen-low"):
    val args = argv(agent => agent.low.run("q").discard)
    assert(args.containsSlice(Seq("--model", "gemini-4-hydrogen-low")), args)

  test("withEffort reaches --effort"):
    val args = argv(agent => agent.withEffort(Effort.High).run("q").discard)
    assert(args.containsSlice(Seq("--effort", "high")), args)
