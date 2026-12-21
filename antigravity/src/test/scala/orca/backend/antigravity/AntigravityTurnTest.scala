package orca.backend.antigravity

import orca.testkit.Effects.given
import orca.AgentTurnFailed
import orca.agents.{BackendTag, Model, WireSessionId}
import orca.backend.{
  AgentResult,
  AskUserChannel,
  ChannelEvent,
  LiveTurn,
  TurnEvent,
  TurnEventConformance
}
import orca.backend.mcp.AskUserSession
import orca.events.{TurnDebit, Usage}
import orca.subprocess.FakePipedCliProcess
import ox.{Ox, forkUser, supervised}

class AntigravityTurnTest extends munit.FunSuite:

  private def liveTest(name: String)(body: Ox ?=> Unit): Unit =
    test(name)(supervised(body))

  private def resource(name: String): List[String] =
    val source = scala.io.Source.fromResource(s"orca/backend/antigravity/$name")
    try source.getLines().filter(_.nonEmpty).toList
    finally source.close()

  /** Replays `lines` (and `stderr`) as a finished agy process. */
  private def replay(
      lines: List[String],
      stderr: List[String] = Nil,
      configuredModel: Option[Model] = None,
      openingPrompt: Option[String] = None,
      outputSchema: Option[String] = None
  )(using Ox): LiveTurn[BackendTag.Antigravity.type] =
    val process = new FakePipedCliProcess()
    // Filled before the turn starts: settling closes the process's streams, so
    // stderr queued after that would be lost.
    lines.foreach(process.enqueueStdout)
    stderr.foreach(process.enqueueStderr)
    process.closeStdout()
    process.closeStderr()
    AntigravityTurn(
      process,
      configuredModel = configuredModel,
      openingPrompt = openingPrompt,
      outputSchema = outputSchema,
      askUser = AskUserChannel.Unavailable
    )

  private def succeeded(
      live: LiveTurn[BackendTag.Antigravity.type]
  ): (List[TurnEvent], AgentResult[BackendTag.Antigravity.type]) =
    val events = live.events.toList
    TurnEventConformance.assertGrammar(events, completedNormally = true)
    val Right(result) = live.awaitResult(): @unchecked
    (events, result)

  liveTest("a text turn streams deltas and settles with the response"):
    val (events, result) = succeeded(replay(resource("init-with-model.jsonl")))
    assertEquals(
      events,
      List(
        TurnEvent.AssistantTextDelta("Hi! How can "),
        TurnEvent.AssistantTextDelta("I help you today?"),
        TurnEvent.AssistantTextDelta("\n"),
        TurnEvent.AssistantMessageEnd
      )
    )
    assertEquals(result.output, "Hi! How can I help you today?\n")
    assertEquals(WireSessionId.value(result.wireId), "0ec90a44")

  liveTest("the model init reports wins over the configured one"):
    val (_, result) = succeeded(
      replay(
        resource("init-with-model.jsonl"),
        configuredModel = Some(Model("gemini-4-hydrogen"))
      )
    )
    assertEquals(result.model, Some(Model("gemini-4-hydrogen-low")))

  liveTest("the configured model is reported when init names none"):
    val (_, result) = succeeded(
      replay(
        resource("tool-calls.jsonl"),
        configuredModel = Some(Model("gemini-4-hydrogen"))
      )
    )
    assertEquals(result.model, Some(Model("gemini-4-hydrogen")))

  liveTest("tool steps become calls and results, one message per request"):
    val (events, _) = succeeded(replay(resource("tool-calls.jsonl")))
    val shape = events.collect:
      case TurnEvent.AssistantToolCall(name, _)   => s"call $name"
      case TurnEvent.ToolResult(Some(name), _, _) => s"result $name"
      case TurnEvent.AssistantMessageEnd          => "end"
    assertEquals(
      shape,
      List(
        "call write_file",
        "result write_file",
        "end",
        "call read_file",
        "result read_file",
        "end",
        "call run_command",
        "result run_command",
        "end",
        "end"
      )
    )

  liveTest("a subagent step is an invoke_subagent call and result"):
    val (events, _) = succeeded(replay(resource("subagent.jsonl")))
    val calls = events.collect:
      case e @ TurnEvent.AssistantToolCall("invoke_subagent", _)   => e
      case e @ TurnEvent.ToolResult(Some("invoke_subagent"), _, _) => e
    assertEquals(
      calls,
      List(
        TurnEvent.AssistantToolCall("invoke_subagent", "File Creator"),
        TurnEvent.ToolResult(
          Some("invoke_subagent"),
          ok = true,
          "File Creator"
        )
      )
    )

  liveTest("an empty text delta is not emitted"):
    val (events, _) = succeeded(replay(resource("subagent.jsonl")))
    assert(
      !events.contains(TurnEvent.AssistantTextDelta("")),
      events.toString
    )

  liveTest("a tool step in ERROR is a failed result carrying the message"):
    val (events, _) = succeeded(replay(resource("tool-failures.jsonl")))
    assert(
      events.contains(
        TurnEvent
          .ToolResult(Some("read_file"), ok = false, "file does not exist")
      ),
      events.toString
    )

  /** The tool names shown for one MCP step on `server`/`tool` that goes
    * `ACTIVE` then `finalState`.
    */
  private def shownMcpCall(server: String, tool: String, finalState: String)(
      using Ox
  ): List[TurnEvent] =
    val step =
      s""""conversation_id":"c","step_index":1,"step_type":"tool","tool_name":"call_mcp_tool","tool_info":{"name":"call_mcp_tool","parameters":{"Arguments":{},"ServerName":"$server","ToolName":"$tool"}"""
    val (events, _) = succeeded(
      replay(
        List(
          """{"event":"init","conversation_id":"c"}""",
          s"""{"event":"step_update","step_update":{"state":"ACTIVE",$step}}}""",
          s"""{"event":"step_update","step_update":{"state":"$finalState",$step,"output":"ok","error":{"message":"no"}}}}""",
          """{"event":"result","result":{"conversation_id":"c","status":"SUCCESS","response":""}}"""
        )
      )
    )
    events.filter:
      case _: (TurnEvent.AssistantToolCall | TurnEvent.ToolResult) => true
      case _                                                       => false

  liveTest("an MCP call is named after its server and tool"):
    assertEquals(
      shownMcpCall("github", "get_issue", "DONE").collect:
        case TurnEvent.AssistantToolCall(name, _) => name
      ,
      List("github/get_issue")
    )

  liveTest("a failed orca ask_user step is dropped"):
    assertEquals(shownMcpCall("orca", "ask_user", "ERROR"), Nil)

  liveTest("another server's ask_user tool is shown"):
    assertEquals(shownMcpCall("other", "ask_user", "DONE").size, 2)

  liveTest("an orca tool other than ask_user is shown"):
    assertEquals(shownMcpCall("orca", "ask_user_later", "DONE").size, 2)

  liveTest("every update of an orca ask_user step is dropped"):
    val (events, _) = succeeded(replay(resource("mcp-call.jsonl")))
    assert(
      !events.exists:
        case TurnEvent.AssistantToolCall(name, _)   => name.contains("ask_user")
        case TurnEvent.ToolResult(name, _, content) =>
          name.exists(_.contains("ask_user")) || content.contains("TEAL")
        case _ => false
      ,
      events.toString
    )

  liveTest("an ask_user question surfaces as a UserQuestion and is answered"):
    val askUser = AskUserSession.allocate()
    val process = new FakePipedCliProcess()
    val live = AntigravityTurn(
      process,
      configuredModel = None,
      openingPrompt = None,
      outputSchema = None,
      askUser = AskUserChannel.Mcp(askUser)
    )
    assert(live.canAskUser)
    val answer = forkUser(askUser.bridge.ask("Which colour?"))
    live.events.next() match
      case TurnEvent.Question(ChannelEvent.UserQuestion(question, respond)) =>
        assertEquals(question, "Which colour?")
        respond("teal")
      case other => fail(s"expected a question; got: $other")
    assertEquals(answer.join(), "teal")
    process.closeStdout()
    process.closeStderr()
    val _ = live.events.toList

  liveTest("turn usage sums every model request's usage"):
    val (_, result) = succeeded(replay(resource("tool-calls.jsonl")))
    assertEquals(
      result.usage,
      Usage(
        freshInputTokens = 11727L + 2443L + 2127L + 2144L,
        cacheReadInputTokens = 0L + 9498L + 9892L + 9970L,
        cacheWriteInputTokens = 0L,
        outputTokens = 191L + 45L + 61L + 51L,
        reasoningOutputTokens = 149L + 14L + 17L + 49L,
        cost = None,
        apiCalls = Some(4L)
      )
    )

  liveTest("a resumed turn's usage excludes the conversation's earlier turns"):
    val (_, result) = succeeded(replay(resource("resume.jsonl")))
    assertEquals(
      result.usage,
      Usage(
        freshInputTokens = 2436L,
        cacheReadInputTokens = 9498L,
        cacheWriteInputTokens = 0L,
        outputTokens = 16L,
        reasoningOutputTokens = 13L,
        cost = None,
        apiCalls = Some(1L)
      )
    )

  liveTest("a structured turn's output is the parsed structured_output"):
    val (_, result) = succeeded(
      replay(
        resource("structured-output-with-tools.jsonl"),
        outputSchema = Some("{}")
      )
    )
    assertEquals(result.output, """{"lines":1}""")

  liveTest("a success without init takes the result's conversation id"):
    val (_, result) = succeeded(
      replay(
        List(
          """{"event":"step_update","step_update":{"conversation_id":"c1","step_index":1,"state":"DONE","step_type":"agent_response","text_delta":"ok"}}""",
          """{"event":"result","result":{"conversation_id":"c1","status":"SUCCESS","response":"ok"}}"""
        )
      )
    )
    assertEquals(WireSessionId.value(result.wireId), "c1")

  liveTest("an ERROR result fails the turn with agy's error"):
    val live = replay(
      resource("error-unknown-model.jsonl"),
      stderr = resource("error-unknown-model.stderr.txt")
    )
    val _ = live.events.toList
    val ex = intercept[AgentTurnFailed](live.awaitResult())
    assert(ex.getMessage.contains("invalid model selection"), ex.getMessage)

  liveTest("a failed turn is debited the step usage seen"):
    val live = replay(
      resource("error-interrupted.jsonl"),
      stderr = resource("error-interrupted.stderr.txt")
    )
    val _ = live.events.toList
    val ex = intercept[AgentTurnFailed](live.awaitResult())
    assertEquals(
      ex.debit,
      TurnDebit.Observed(
        Usage(11702L, 0L, 0L, 669L, 615L, None, Some(1L)),
        None
      )
    )

  liveTest("a denied resumed turn is debited its steps, not the conversation"):
    val live = replay(resource("resume-other-cwd-denied.jsonl"))
    val _ = live.events.toList
    val ex = intercept[AgentTurnFailed](live.awaitResult())
    assertEquals(
      ex.debit,
      TurnDebit.Observed(
        Usage(12175L, 0L, 0L, 139L, 99L, None, Some(1L)),
        None
      )
    )

  liveTest("a stream ending without a result is debited the step usage seen"):
    val live = replay(
      List(
        """{"event":"init","conversation_id":"c1"}""",
        """{"event":"step_update","step_update":{"conversation_id":"c1","step_index":1,"state":"DONE","step_type":"agent_response","text_delta":"hi","usage":{"input_tokens":10,"output_tokens":3,"thinking_tokens":1,"cache_read_tokens":4}}}"""
      )
    )
    val _ = live.events.toList
    val ex = intercept[AgentTurnFailed](live.awaitResult())
    assertEquals(
      ex.debit,
      TurnDebit.Observed(Usage(10L, 4L, 0L, 3L, 1L, None, Some(1L)), None)
    )

  liveTest("a result with an unrecognised status fails the turn naming it"):
    val live = replay(
      List(
        """{"event":"init","conversation_id":"c1"}""",
        """{"event":"result","result":{"conversation_id":"c1","status":"CANCELED"}}"""
      )
    )
    val _ = live.events.toList
    val ex = intercept[AgentTurnFailed](live.awaitResult())
    assert(ex.getMessage.contains("CANCELED"), ex.getMessage)

  liveTest("a success without any conversation id fails the turn"):
    val live = replay(
      List(
        """{"event":"result","result":{"conversation_id":"","status":"SUCCESS","response":"ok"}}"""
      )
    )
    val _ = live.events.toList
    val _ = intercept[AgentTurnFailed](live.awaitResult())

  liveTest(
    "a turn whose tools a deny rule blocked succeeds with failed results"
  ):
    val (events, _) = succeeded(replay(resource("denied-by-rule.jsonl")))
    assert(
      events.exists:
        case TurnEvent.ToolResult(Some("write_file"), false, _) => true
        case _                                                  => false
      ,
      events.toString
    )

  liveTest("a print timeout's preamble is dropped and its error surfaced"):
    val live = replay(
      resource("error-print-timeout.jsonl"),
      stderr = resource("error-print-timeout.stderr.txt")
    )
    val errors = live.events.toList.collect:
      case TurnEvent.Error(message) => message
    assert(!errors.exists(_.contains("[agy] print timeout")), errors.toString)
    assert(
      errors.exists(_.contains("error: print timeout")),
      errors.toString
    )

  liveTest("a headless denial fails the turn naming the denied action"):
    val live = replay(resource("denied-headless-command.jsonl"))
    val _ = live.events.toList
    val ex = intercept[AgentTurnFailed](live.awaitResult())
    assert(ex.getMessage.contains("command (Bash)"), ex.getMessage)

  liveTest("the headless-denial stderr line is not surfaced as an error"):
    val live = replay(
      resource("denied-headless-command.jsonl"),
      stderr = resource("denied-headless-command.stderr.txt")
    )
    val errors = live.events.toList.collect { case e: TurnEvent.Error => e }
    assertEquals(errors, Nil)

  liveTest("the opening prompt is emitted before agent output"):
    val live = replay(
      resource("init-with-model.jsonl"),
      openingPrompt = Some("say hi")
    )
    assertEquals(live.events.toList.head, TurnEvent.UserMessage("say hi"))
