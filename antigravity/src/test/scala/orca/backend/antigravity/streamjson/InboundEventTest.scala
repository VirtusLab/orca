package orca.backend.antigravity.streamjson

import com.github.plokhotnyuk.jsoniter_scala.core.JsonReaderException
import orca.events.Usage

class InboundEventTest extends munit.FunSuite:

  private val fixtures = List(
    "ask-question-headless",
    "denied-by-rule",
    "denied-headless-command",
    "denied-headless-mcp",
    "error-interrupted",
    "error-print-timeout",
    "error-unknown-conversation",
    "error-unknown-model",
    "init-with-model",
    "mcp-call",
    "resume",
    "resume-first-turn",
    "resume-other-cwd-denied",
    "resume-structured-output",
    "stdin-prompt",
    "structured-output",
    "structured-output-with-tools",
    "subagent",
    "tool-calls",
    "tool-failures"
  )

  private def lines(fixture: String): List[String] =
    val source =
      scala.io.Source.fromResource(s"orca/backend/antigravity/$fixture.jsonl")
    try source.getLines().filter(_.nonEmpty).toList
    finally source.close()

  /** The only line of `fixture` containing every one of `fragments`. */
  private def line(fixture: String, fragments: String*): String =
    lines(fixture).filter(l => fragments.forall(l.contains)) match
      case List(l) => l
      case other   =>
        fail(s"expected one line of $fixture, found ${other.size}")

  test("init without a model"):
    val l =
      """{"event":"init","conversation_id":"0b82f349","init":{"cwd":"/work","tools":["view_file"],"permission_mode":"request-review"}}"""
    assertEquals(InboundEvent.parse(l), InboundEvent.Init("0b82f349", None))

  test("init echoes the --model value"):
    assertEquals(
      InboundEvent.parse(line("init-with-model", "\"event\":\"init\"")),
      InboundEvent.Init("0ec90a44", Some("gemini-4-hydrogen-low"))
    )

  test("init without conversation_id fails to parse"):
    intercept[JsonReaderException]:
      InboundEvent.parse("""{"event":"init","init":{"cwd":"/work"}}""")

  test("an active agent_response carries a text delta"):
    val l =
      """{"event":"step_update","step_update":{"conversation_id":"c1","step_index":2,"state":"ACTIVE","step_type":"agent_response","text_delta":"hello"}}"""
    assertEquals(
      InboundEvent.parse(l),
      InboundEvent.AgentResponse(
        StepRef("c1", 2),
        StepState.Active,
        Some("hello"),
        None
      )
    )

  test("a done agent_response maps its usage onto disjoint axes"):
    val l =
      """{"event":"step_update","step_update":{"conversation_id":"c1","step_index":2,"state":"DONE","step_type":"agent_response","text_delta":"\n","duration_seconds":1.83,"usage":{"input_tokens":11732,"output_tokens":23,"thinking_tokens":21,"cache_read_tokens":0,"total_tokens":11755}}}"""
    InboundEvent.parse(l) match
      case InboundEvent.AgentResponse(_, StepState.Done, Some("\n"), usage) =>
        assertEquals(
          usage,
          Some(
            Usage(
              freshInputTokens = 11732L,
              cacheReadInputTokens = 0L,
              cacheWriteInputTokens = 0L,
              outputTokens = 23L,
              reasoningOutputTokens = 21L,
              cost = None,
              apiCalls = Some(1L)
            )
          )
        )
      case other => fail(s"unexpected $other")

  test("cache reads are not subtracted from input_tokens"):
    InboundEvent.parse(line("resume", "\"step_index\":5", "DONE")) match
      case InboundEvent.AgentResponse(_, _, _, Some(usage)) =>
        assertEquals(
          (usage.freshInputTokens, usage.cacheReadInputTokens),
          (2436L, 9498L)
        )
      case other => fail(s"unexpected $other")

  test("an active tool step is the call, with its raw parameters"):
    assertEquals(
      InboundEvent.parse(line("tool-calls", "run_command", "ACTIVE")),
      InboundEvent.ToolStep(
        step = StepRef("d3c65fd7", 6),
        state = StepState.Active,
        toolName = Some("run_command"),
        parameters = """{"CommandLine":"cat a.txt"}""",
        mcpTarget = None,
        output = None,
        error = None
      )
    )

  test("a done tool step carries its output"):
    InboundEvent.parse(line("tool-calls", "run_command", "DONE")) match
      case s: InboundEvent.ToolStep =>
        assertEquals(
          s.output,
          Some("Command exited with code 0.\n\nCommand output:\nalpha\r\n")
        )
      case other => fail(s"unexpected $other")

  test("a done write step has no output"):
    InboundEvent.parse(line("tool-calls", "write_file", "DONE")) match
      case s: InboundEvent.ToolStep =>
        assertEquals((s.state, s.output, s.error), (StepState.Done, None, None))
      case other => fail(s"unexpected $other")

  test("a failed tool step carries the error message"):
    InboundEvent.parse(line("tool-failures", "read_file", "ERROR")) match
      case s: InboundEvent.ToolStep =>
        assertEquals(
          (s.state, s.error),
          (StepState.Error, Some("file does not exist"))
        )
      case other => fail(s"unexpected $other")

  test("a call_mcp_tool step names its server and tool"):
    InboundEvent.parse(line("mcp-call", "call_mcp_tool", "ACTIVE")) match
      case s: InboundEvent.ToolStep =>
        assertEquals(s.mcpTarget, Some(McpTarget("orca", "ask_user")))
      case other => fail(s"unexpected $other")

  test("a subagent step names the subagents' roles"):
    assertEquals(
      InboundEvent.parse(line("subagent", "invoke_subagent", "ACTIVE")),
      InboundEvent.SubagentStep(
        StepRef("3952cd76", 3),
        StepState.Active,
        List("File Creator")
      )
    )

  test("a step agy itself types as unknown keeps the raw type"):
    InboundEvent.parse(
      line("ask-question-headless", "\"step_type\":\"unknown\"")
    ) match
      case InboundEvent.OtherStep(_, _, stepType) =>
        assertEquals(stepType, StepType.Unknown("unknown"))
      case other => fail(s"unexpected $other")

  test("an unrecognised state keeps the raw value"):
    val l =
      """{"event":"step_update","step_update":{"conversation_id":"c1","step_index":0,"state":"PAUSED","step_type":"user_input"}}"""
    assertEquals(
      InboundEvent.parse(l),
      InboundEvent.OtherStep(
        StepRef("c1", 0),
        StepState.Unknown("PAUSED"),
        StepType.UserInput
      )
    )

  test("a step without step_index fails to parse"):
    intercept[JsonReaderException]:
      InboundEvent.parse(
        """{"event":"step_update","step_update":{"conversation_id":"c1","state":"DONE","step_type":"tool"}}"""
      )

  test("a step without conversation_id fails to parse"):
    intercept[JsonReaderException]:
      InboundEvent.parse(
        """{"event":"step_update","step_update":{"step_index":0,"state":"DONE","step_type":"user_input"}}"""
      )

  test("a result without status fails to parse"):
    intercept[JsonReaderException]:
      InboundEvent.parse(
        """{"event":"result","result":{"conversation_id":"c1","response":"hi"}}"""
      )

  test("a successful result"):
    val l =
      """{"event":"result","result":{"conversation_id":"c1","status":"SUCCESS","response":"hello\n","duration_seconds":6.85,"num_turns":1,"usage":{"input_tokens":11732,"output_tokens":23,"thinking_tokens":21,"cache_read_tokens":0,"total_tokens":11755}}}"""
    assertEquals(
      InboundEvent.parse(l),
      InboundEvent.Result(
        conversationId = Some("c1"),
        status = ResultStatus.Success,
        response = "hello\n",
        error = None,
        structuredOutput = None,
        deniedActions = Nil,
        usage = Usage(
          freshInputTokens = 11732L,
          cacheReadInputTokens = 0L,
          cacheWriteInputTokens = 0L,
          outputTokens = 23L,
          reasoningOutputTokens = 21L,
          cost = None,
          apiCalls = None
        )
      )
    )

  test("a result carries the structured output as raw JSON"):
    InboundEvent.parse(line("structured-output", "\"event\":\"result\"")) match
      case r: InboundEvent.Result =>
        assertEquals(
          r.structuredOutput,
          Some("""{"answer":42,"note":"6 multiplied by 7 equals 42."}""")
        )
      case other => fail(s"unexpected $other")

  test("a result lists the actions a headless turn could not ask for"):
    InboundEvent.parse(
      line("denied-headless-command", "\"event\":\"result\"")
    ) match
      case r: InboundEvent.Result =>
        assertEquals(r.deniedActions, List(DeniedAction("command", "Bash")))
      case other => fail(s"unexpected $other")

  test("a failure before a conversation opens has no conversation id"):
    InboundEvent.parse(
      line("error-unknown-model", "\"event\":\"result\"")
    ) match
      case r: InboundEvent.Result =>
        assertEquals(
          (
            r.conversationId,
            r.status,
            r.error.exists(_.startsWith("invalid model"))
          ),
          (None, ResultStatus.Error, true)
        )
      case other => fail(s"unexpected $other")

  test("an unrecognised status keeps the raw value"):
    InboundEvent.parse(
      """{"event":"result","result":{"conversation_id":"c1","status":"CANCELED"}}"""
    ) match
      case r: InboundEvent.Result =>
        assertEquals(r.status, ResultStatus.Unknown("CANCELED"))
      case other => fail(s"unexpected $other")

  test("an unrecognised event keeps its name"):
    assertEquals(
      InboundEvent.parse("""{"event":"heartbeat"}"""),
      InboundEvent.Unknown("heartbeat")
    )

  test("every captured line parses to a known event, state and status"):
    val unknown = fixtures
      .flatMap(f => lines(f).map(f -> _))
      .filter: (_, l) =>
        InboundEvent.parse(l) match
          case _: InboundEvent.Unknown       => true
          case e: InboundEvent.AgentResponse => isUnknown(e.state)
          case e: InboundEvent.ToolStep      => isUnknown(e.state)
          case e: InboundEvent.SubagentStep  => isUnknown(e.state)
          case InboundEvent.OtherStep(_, s, StepType.Unknown(raw)) =>
            isUnknown(s) || raw != "unknown"
          case e: InboundEvent.OtherStep => isUnknown(e.state)
          case e: InboundEvent.Result    =>
            e.status match
              case _: ResultStatus.Unknown => true
              case _                       => false
          case _: InboundEvent.Init => false
    assertEquals(unknown, Nil)

  private def isUnknown(s: StepState): Boolean = s match
    case _: StepState.Unknown => true
    case _                    => false
