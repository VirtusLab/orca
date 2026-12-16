package orca.backend.opencode

import orca.effect.{Host, Network}
import orca.testkit.Effects.given
import orca.AgentTurnFailed
import orca.agents.BackendTag
import orca.events.TurnDebit
import orca.backend.{
  ApprovalDecision,
  AskUserChannel,
  LiveTurn,
  ChannelEvent,
  TurnEvent,
  TurnEventConformance,
  StreamSource
}
import ox.{Ox, ResourceScope, supervised}

/** Frames follow opencode 2.5.1's `GET /api/event` (captured 2026-12-16). */
class OpencodeTurnTest extends munit.FunSuite:

  /** `OpencodeTurn` forks its reader into the caller's per-turn Ox, so
    * construction needs a `using Ox`. Run each test body in a fresh supervised
    * scope that provides it — keeping build + consume in one scope so the
    * reader fork isn't cancelled before the events are drained.
    */
  private def liveTest(name: String)(body: Ox ?=> Any): Unit =
    test(name)(supervised(body))

  /** Records POSTs and PATCHes; never serves the event stream (the source is
    * injected directly).
    */
  private class RecordingHttp extends OpencodeHttp:
    var posts: List[(String, String)] = Nil
    def postJson(path: String, body: String)(using Network): String =
      posts = posts :+ (path -> body); ""
    var patches: List[(String, String)] = Nil
    def patchJson(path: String, body: String)(using Network): String =
      patches = patches :+ (path -> body); ""
    def get(path: String)(using Network): String = ""
    def events()(using Network, ResourceScope): StreamSource = empty

  private def empty: StreamSource = new StreamSource:
    def lines(using Host): Iterator[String] = Iterator.empty
    def errorLines(using Host): Iterator[String] = Iterator.empty
    def interrupt()(using Host): Unit = ()
    def tryExitCode(using Host): Option[Int] = Some(0)

  private def source(rawLines: List[String]): StreamSource = new StreamSource:
    def lines(using Host): Iterator[String] = rawLines.iterator
    def errorLines(using Host): Iterator[String] = Iterator.empty
    def interrupt()(using Host): Unit = ()
    def tryExitCode(using Host): Option[Int] = Some(0)

  /** A stream with no frames that stays open until interrupted. */
  private def openUntilInterrupted: StreamSource = new StreamSource:
    private val closed = new java.util.concurrent.CountDownLatch(1)
    def lines(using Host): Iterator[String] = new Iterator[String]:
      def hasNext: Boolean =
        closed.await()
        false
      def next(): String = throw new NoSuchElementException
    def errorLines(using Host): Iterator[String] = Iterator.empty
    def interrupt()(using Host): Unit = closed.countDown()
    def tryExitCode(using Host): Option[Int] = Some(0)

  /** One SSE line for an event of `tpe` whose `data` is `fields` plus the
    * session id.
    */
  private def ev(tpe: String, fields: String, session: String = "ses_A") =
    val sep = if fields.isEmpty then "" else ","
    s"""data: {"id":"evt_1","created":1,"type":"$tpe","data":{"sessionID":"$session"$sep$fields}}"""

  private def text(delta: String) =
    ev("session.text.delta", s""""delta":"$delta"""")

  private def stepStarted =
    ev(
      "session.step.started",
      """"agent":"build","model":{"id":"haiku","providerID":"claude-agent","variant":"default"}"""
    )

  private def stepEnded(
      input: Long,
      output: Long,
      cost: String = "0",
      reasoning: Long = 0
  ) =
    ev(
      "session.step.ended",
      s""""finish":"stop","tokens":{"input":$input,"output":$output,"reasoning":$reasoning,"cache":{"read":1,"write":3}},"cost":$cost"""
    )

  private val succeeded = ev("session.execution.succeeded", "")

  private def startTurn(
      lines: List[String],
      session: String = "ses_A"
  )(using Ox): (LiveTurn[BackendTag.Opencode.type], RecordingHttp) =
    val http = new RecordingHttp
    val live = OpencodeTurn(
      source(lines),
      http,
      session,
      outputSchema = None,
      askUser = AskUserChannel.Native
    )
    (live, http)

  liveTest("a step's text deltas render as one message"):
    val (live, _) = startTurn(
      List(stepStarted, text("Hel"), text("lo"), stepEnded(10, 2), succeeded)
    )
    val events = live.events.toList
    assertEquals(
      events,
      List(
        TurnEvent.AssistantTextDelta("Hel"),
        TurnEvent.AssistantTextDelta("lo"),
        TurnEvent.AssistantMessageEnd
      )
    )
    TurnEventConformance.assertGrammar(events, completedNormally = true)

  liveTest("the result is the last message's text"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        text("Let me look."),
        stepEnded(10, 2),
        stepStarted,
        text("Done"),
        stepEnded(20, 4),
        succeeded
      )
    )
    assertEquals(live.awaitResult().toOption.get.output, "Done")

  liveTest("the result is earlier text when the last message has none"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        text("Done"),
        stepEnded(10, 2),
        stepStarted,
        stepEnded(20, 4),
        succeeded
      )
    )
    assertEquals(live.awaitResult().toOption.get.output, "Done")

  liveTest("usage sums every step's tokens and cost"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        stepEnded(10, 2, cost = "0.5", reasoning = 1),
        stepStarted,
        text("x"),
        stepEnded(20, 4, cost = "0.25", reasoning = 5),
        succeeded
      )
    )
    val usage = live.awaitResult().toOption.get.usage
    assertEquals(usage.freshInputTokens, 30L)
    assertEquals(usage.cacheReadInputTokens, 2L)
    assertEquals(usage.cacheWriteInputTokens, 6L)
    assertEquals(usage.outputTokens, 6L)
    assertEquals(usage.reasoningOutputTokens, 6L)
    assertEquals(usage.cost, Some(BigDecimal("0.75")))

  liveTest("the result's model is the step's provider/model"):
    val (live, _) = startTurn(
      List(stepStarted, text("x"), stepEnded(1, 1), succeeded)
    )
    assertEquals(
      live.awaitResult().toOption.get.model.map(_.name),
      Some("claude-agent/haiku")
    )

  liveTest("reasoning deltas are thinking, not text"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        ev("session.reasoning.delta", """"ordinal":0,"delta":"hmm""""),
        text("answer"),
        stepEnded(1, 1),
        succeeded
      )
    )
    val events = live.events.toList
    assertEquals(events.head, TurnEvent.AssistantThinkingDelta("hmm"))
    assertEquals(live.awaitResult().toOption.get.output, "answer")

  liveTest("a tool call renders with the name announced for its call id"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        ev("session.tool.input.started", """"id":"call_1","name":"read""""),
        ev(
          "session.tool.called",
          """"id":"call_1","input":{"path":"note.txt"},"executed":false"""
        ),
        ev(
          "session.tool.success",
          """"id":"call_1","content":[{"type":"text","text":"hello"}],"executed":false"""
        ),
        stepEnded(1, 1),
        succeeded
      )
    )
    val events = live.events.toList
    assertEquals(
      events.take(2),
      List(
        TurnEvent.AssistantToolCall("read", """{"path":"note.txt"}"""),
        TurnEvent.ToolResult(Some("read"), ok = true, "hello")
      )
    )
    TurnEventConformance.assertGrammar(events, completedNormally = true)

  liveTest("a tool call with no announced name renders as tool"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        ev("session.tool.called", """"id":"call_1","input":{}"""),
        stepEnded(1, 1),
        succeeded
      )
    )
    assertEquals(
      live.events.toList.head,
      TurnEvent.AssistantToolCall("tool", "{}")
    )

  liveTest("a failed tool call renders its error message"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        ev("session.tool.input.started", """"id":"call_1","name":"shell""""),
        ev(
          "session.tool.failed",
          """"id":"call_1","error":{"type":"tool","message":"boom"},"executed":false"""
        ),
        stepEnded(1, 1),
        succeeded
      )
    )
    assertEquals(
      live.events.toList.head,
      TurnEvent.ToolResult(Some("shell"), ok = false, "boom")
    )

  liveTest("events for other sessions are dropped"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        ev("session.text.delta", """"delta":"other"""", session = "ses_B"),
        text("mine"),
        stepEnded(1, 1),
        succeeded
      )
    )
    assertEquals(live.awaitResult().toOption.get.output, "mine")

  liveTest("blank, comment, and event: framing lines are skipped"):
    val (live, _) = startTurn(
      List(
        "",
        ": heartbeat",
        "event: message",
        stepStarted,
        text("ok"),
        stepEnded(1, 1),
        succeeded
      )
    )
    assertEquals(live.awaitResult().toOption.get.output, "ok")

  liveTest("success without any step fails the turn"):
    val (live, _) = startTurn(List(succeeded))
    val _ = live.events.toList
    intercept[AgentTurnFailed](live.awaitResult())

  liveTest("session.execution.failed fails the turn with its message"):
    val (live, _) = startTurn(
      List(
        ev(
          "session.execution.failed",
          """"error":{"type":"provider.free-limit","message":"Free usage limit reached.","status":429}"""
        )
      )
    )
    val _ = live.events.toList
    val e = intercept[AgentTurnFailed](live.awaitResult())
    assert(e.getMessage.contains("Free usage limit reached."), e.getMessage)

  liveTest("session.execution.interrupted fails the turn"):
    val (live, _) = startTurn(
      List(ev("session.execution.interrupted", """"reason":"user""""))
    )
    val _ = live.events.toList
    intercept[AgentTurnFailed](live.awaitResult())

  liveTest("a failed turn with no finished step debits nothing"):
    val decoder = OpencodeDecoder(new RecordingHttp, "ses_A")
    assertEquals(decoder.failedTurnDebit(decoder.init), TurnDebit.Unobserved)

  liveTest("a turn failing after finished steps debits what they spent"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        stepEnded(10, 2, cost = "0.5"),
        ev("session.execution.failed", """"error":{"message":"x"}""")
      )
    )
    val _ = live.events.toList
    val e = intercept[AgentTurnFailed](live.awaitResult())
    e.debit match
      case TurnDebit.Observed(usage, model) =>
        assertEquals(usage.freshInputTokens, 10L)
        assertEquals(usage.cost, Some(BigDecimal("0.5")))
        assertEquals(model.map(_.name), Some("claude-agent/haiku"))
      case other => fail(s"expected an observed debit, got $other")

  liveTest("an ended turn clears the session's permission rules"):
    val (live, http) = startTurn(
      List(stepStarted, text("ok"), stepEnded(1, 1), succeeded)
    )
    val _ = live.awaitResult()
    assertEquals(
      http.patches,
      List("/api/session/ses_A" -> """{"permissions":[]}""")
    )

  liveTest("a failure after assistant activity still ends the message"):
    val (live, _) = startTurn(
      List(
        stepStarted,
        text("partial"),
        ev("session.execution.failed", """"error":{"message":"x"}""")
      )
    )
    val events = live.events.toList
    assertEquals(events.last, TurnEvent.AssistantMessageEnd)
    TurnEventConformance.assertGrammar(events, completedNormally = true)

  liveTest("answering a question form POSTs its first field's answer"):
    val (live, http) = startTurn(
      List(
        """data: {"id":"evt_1","created":1,"type":"form.created","data":{"form":{"id":"frm_1","sessionID":"ses_A","title":"Questions","metadata":{"kind":"question"},"fields":[{"key":"q0","title":"Colour preference","description":"Red or blue?","type":"string"}]}}}""",
        succeeded
      )
    )
    live.events.foreach:
      case TurnEvent.Question(ChannelEvent.UserQuestion(q, respond)) =>
        assertEquals(q, "Red or blue?")
        respond("Blue")
      case _ => ()
    assertEquals(
      http.posts,
      List(
        "/api/session/ses_A/form/frm_1/reply" -> """{"answer":{"q0":"Blue"}}"""
      )
    )

  liveTest("a form that is not a question is ignored"):
    val (live, _) = startTurn(
      List(
        """data: {"id":"evt_1","created":1,"type":"form.created","data":{"form":{"id":"frm_1","sessionID":"ses_A","title":"Login","fields":[{"key":"user","type":"string"}]}}}""",
        stepStarted,
        text("ok"),
        stepEnded(1, 1),
        succeeded
      )
    )
    assert(!live.events.exists(_.isInstanceOf[TurnEvent.Question]))

  private def permissionReplyPost(
      decision: ApprovalDecision
  )(using Ox): List[(String, String)] =
    val (live, http) = startTurn(
      List(
        ev(
          "permission.asked",
          """"id":"per_1","action":"shell","resources":["echo hi"],"save":["echo *"]"""
        ),
        succeeded
      )
    )
    live.events.foreach:
      case TurnEvent.Approval(ChannelEvent.ApproveTool(tool, input, respond)) =>
        assertEquals(tool, "shell")
        assertEquals(input, "echo hi")
        respond(decision)
      case _ => ()
    http.posts

  liveTest("approving a permission request POSTs decision=once"):
    assertEquals(
      permissionReplyPost(ApprovalDecision.Allow),
      List(
        "/api/session/ses_A/permission/per_1/reply" -> """{"decision":"once"}"""
      )
    )

  liveTest("denying a permission request POSTs decision=reject"):
    assertEquals(
      permissionReplyPost(ApprovalDecision.Deny),
      List(
        "/api/session/ses_A/permission/per_1/reply" -> """{"decision":"reject"}"""
      )
    )

  liveTest("canAskUser reflects the constructor flag"):
    val http = new RecordingHttp
    val live =
      OpencodeTurn(
        empty,
        http,
        "ses_A",
        None,
        AskUserChannel.Unavailable
      )
    assertEquals(live.canAskUser, false)

  liveTest(
    "a cancel before any settle interrupts the session once; a repeat cancel() does not re-post"
  ):
    val http = new RecordingHttp
    val live = OpencodeTurn(
      openUntilInterrupted,
      http,
      "ses_A",
      None,
      AskUserChannel.Unavailable
    )
    live.cancel()
    live.cancel()
    assertEquals(
      http.posts,
      List("/api/session/ses_A/interrupt?resume=false" -> "{}")
    )
