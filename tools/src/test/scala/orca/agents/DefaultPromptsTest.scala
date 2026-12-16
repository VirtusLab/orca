package orca.agents

import orca.backend.{AgentResult, Interaction, ObservedTurn}
import orca.events.OrcaListener
import orca.json.JsonData
import orca.testkit.Effects.given
import orca.testkit.ScriptedBackend
import ox.supervised

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt

private case class RetryAnswer(value: Int) derives JsonData

class DefaultPromptsTest extends munit.FunSuite:
  private val input = """{"task":"refactor"}"""
  private val schema = """{"type":"object"}"""
  private val config = AgentConfig()
  private val failed = """{"name":"widget"""
  private val parseError = "expected '}' at offset 15"

  test("autonomous prompt for a RawText backend ships the schema and rules"):
    // Nothing on the wire holds a RawText backend to the schema on every turn,
    // so the prompt carries the whole contract.
    val prompt = DefaultPrompts
      .autonomous(input, schema, config, StructuredOutputMode.RawText)
    assert(prompt.contains(input))
    assert(prompt.contains(schema))
    assert(prompt.contains("no markdown code fences"))

  test(
    "autonomous prompt for a Tool backend replaces the schema and JSON rules " +
      "with the tool instruction"
  ):
    // The CLI-injected StructuredOutput tool already carries the schema and
    // makes the call mandatory, so repeating either would be dead weight — and
    // "raw JSON only" would contradict the wire.
    val prompt = DefaultPrompts
      .autonomous(input, schema, config, StructuredOutputMode.Tool)
    assert(prompt.contains(input))
    assert(prompt.contains("calling the StructuredOutput tool"))
    assert(!prompt.contains(schema))
    assert(!prompt.contains("raw JSON only"))

  test("retry prompt for a RawText backend repeats the raw-JSON rules"):
    val prompt = DefaultPrompts.retry(
      failedResponse = failed,
      parseError = parseError,
      outputSchema = schema,
      mode = StructuredOutputMode.RawText
    )
    assert(prompt.contains(failed))
    assert(prompt.contains(parseError))
    assert(prompt.contains("no markdown code fences"))

  test("retry prompt for a RawText backend ends with the schema"):
    // The terminal shows the corrective prompt as one truncated line, so the
    // parse error must come before the schema.
    val prompt = DefaultPrompts.retry(
      failedResponse = failed,
      parseError = parseError,
      outputSchema = schema,
      mode = StructuredOutputMode.RawText
    )
    assert(prompt.stripTrailing.endsWith(schema), prompt)

  test("retry turn on a RawText backend repeats the output schema"):
    // Repeat the schema so the corrective turn carries the full output contract.
    given orca.InStage = orca.InStage.unsafe
    // The reply callback is the only place the sent turns are visible. The refs
    // are method-local and written on the test thread; an actor would add a
    // scope for two writes, and `AtomicReference` matches the other recording
    // tests in this module.
    val prompts = AtomicReference[List[String]](Nil)
    val schemas = AtomicReference[Option[String]](None)
    val backend = ScriptedBackend.replying(BackendTag.Pi): turn =>
      schemas.set(turn.outputSchema)
      val sent = prompts.updateAndGet(turn.prompt :: _)
      if sent.size == 1 then "not json" else """{"value":1}"""
    val interaction: Interaction = new Interaction:
      val listeners: List[OrcaListener] = Nil
      def drive[B <: BackendTag](turn: ObservedTurn[B])(using
          orca.effect.Host
      ): AgentResult[B] =
        throw new UnsupportedOperationException("autonomous only")
    val call = new AgentCall[BackendTag.Pi.type, RetryAnswer](
      backend = backend,
      config = AgentConfig(retrySchedule =
        ox.scheduling.Schedule.fixedInterval(1.milli).maxRetries(1)
      ),
      prompts = DefaultPrompts,
      events = OrcaListener.noop,
      interaction = interaction,
      agentName = "pi"
    )
    supervised:
      assertEquals(call.autonomous.run("anything"), RetryAnswer(1))
    val sent = prompts.get().reverse
    val schema = schemas.get().getOrElse(fail("no schema on the turn"))
    assert(sent.head.contains(schema), sent.head)
    assert(sent(1).contains(schema), sent(1))

  test("retry prompt for a Tool backend asks for the tool call instead"):
    // A corrective turn that asked for raw JSON would talk the model out of the
    // tool call the drain and the result extraction both expect.
    val prompt = DefaultPrompts.retry(
      failedResponse = failed,
      parseError = parseError,
      outputSchema = schema,
      mode = StructuredOutputMode.Tool
    )
    assert(prompt.contains(failed))
    assert(prompt.contains(parseError))
    assert(prompt.contains("calling the StructuredOutput tool"))
    assert(!prompt.contains("raw JSON only"))
    assert(!prompt.contains(schema))

  test(
    "interactive prompt embeds input and schema and does not ask for a marker"
  ):
    val prompt = DefaultPrompts.interactive(input, schema, config)
    assert(prompt.contains(input))
    assert(prompt.contains(schema))
    // The stream-json path validates via --json-schema, not a sentinel marker.
    assert(!prompt.contains("<<<"))
    assert(!prompt.contains("marker"))
