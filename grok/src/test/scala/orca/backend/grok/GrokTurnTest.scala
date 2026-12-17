package orca.backend.grok

import orca.AgentTurnFailed
import orca.agents.{BackendTag, Model, WireSessionId}
import orca.backend.{LiveTurn, TurnEvent, TurnEventConformance}
import orca.effect.Processes
import orca.subprocess.FakePipedCliProcess
import orca.testkit.Effects.given
import ox.{Ox, supervised}

/** Replays stream-json transcripts recorded from grok 2.0.21 on 2026-12-16. */
class GrokTurnTest extends munit.FunSuite:

  private def resource(name: String): List[String] =
    val stream = getClass.getResourceAsStream(s"/orca/backend/grok/$name")
    try
      new String(stream.readAllBytes(), "UTF-8").linesIterator
        .filter(_.nonEmpty)
        .toList
    finally stream.close()

  /** A process that printed `name`'s transcript (and its `.stderr`, if any),
    * then exited with `exitCode`.
    */
  private def replay(
      name: String,
      stderr: Option[String] = None,
      exitCode: Int = 0
  ): FakePipedCliProcess =
    val process = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(exitCode)
    resource(s"$name.jsonl").foreach(process.enqueueStdout)
    stderr.toList.flatMap(resource).foreach(process.enqueueStderr)
    process.closeStdout()
    process.closeStderr()
    process

  private def turn(process: FakePipedCliProcess)(using
      Ox
  ): LiveTurn[BackendTag.Grok.type] =
    GrokTurn(process, openingPrompt = None, outputSchema = None)

  test("a fresh turn with a tool call answers with its last message"):
    supervised:
      val live = turn(replay("fresh-tool-call"))
      val events = live.events.toList
      TurnEventConformance.assertGrammar(events, completedNormally = true)
      assert(events.exists:
        case TurnEvent.AssistantToolCall("read", _) => true
        case _                                      => false)
      val result = live.awaitResult().toOption.get
      assertEquals(result.output, "hello world")
      assertEquals(
        result.wireId,
        WireSessionId[BackendTag.Grok.type](
          "6c285da6-9b93-456e-b845-8b8088f65daf"
        )
      )
      assertEquals(result.model, Some(Model("grok-4.7")))
      assertEquals(result.usage.freshInputTokens, 19807L)
      assertEquals(result.usage.reasoningOutputTokens, 1468L)

  test("a raw-JSON reply is the turn's output"):
    supervised:
      val live = turn(replay("structured"))
      TurnEventConformance.assertGrammar(
        live.events.toList,
        completedNormally = true
      )
      assertEquals(
        live.awaitResult().toOption.get.output,
        """{"word": "hello"}"""
      )

  test("parallel tool calls keep the message grammar"):
    supervised:
      val live = turn(replay("parallel-tools"))
      TurnEventConformance.assertGrammar(
        live.events.toList,
        completedNormally = true
      )
      assertEquals(live.awaitResult().toOption.get.output, "DONE")

  test("a refused tool call ends the turn, failing with grok's stderr reason"):
    supervised:
      val live =
        turn(replay("refused-tool", stderr = Some("refused-tool.stderr")))
      val events = live.events.toList
      assert(
        events.contains(
          TurnEvent.Error(
            "grok: permission required: Execute `echo y > c.txt` was not run, as a headless run cannot ask for approval"
          )
        ),
        events
      )
      val error = intercept[AgentTurnFailed](live.awaitResult())
      assert(error.getMessage.contains("never sent a result event"), error)
      assert(error.getMessage.contains("permission required"), error)

  test("a turn that fails before answering reports its exit code and stderr"):
    supervised:
      val live = turn(
        replay(
          "json-schema-refused",
          stderr = Some("json-schema-refused.stderr"),
          exitCode = 1
        )
      )
      TurnEventConformance.assertGrammar(
        live.events.toList,
        completedNormally = false
      )
      val error = intercept[AgentTurnFailed](live.awaitResult())
      assert(error.getMessage.contains("grok exited with code 1"), error)
      assert(error.getMessage.contains("--json-schema"), error)

  test(
    "narration before a tool call is not the reply of a turn ending silently"
  ):
    supervised:
      val process = new FakePipedCliProcess()
      process.enqueueStdout(
        """{"type":"system","subtype":"init","session_id":"abc","model":"grok-4.7"}"""
      )
      process.enqueueStdout(
        """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"Let me look."}]}}"""
      )
      process.enqueueStdout(
        """{"type":"tool_call","subtype":"started","tool_call":{"readToolCall":{"args":{"path":"a.txt"}}}}"""
      )
      process.enqueueStdout(
        """{"type":"tool_call","subtype":"completed","tool_call":{"readToolCall":{"args":{"path":"a.txt"},"result":{"success":{}}}}}"""
      )
      process.enqueueStdout(
        """{"type":"result","subtype":"success","is_error":false,"result":"Let me look."}"""
      )
      process.closeStdout()
      process.closeStderr()
      val live = turn(process)
      val _ = live.events.toList
      assertEquals(live.awaitResult().toOption.get.output, "")

  test("an unsuccessful result fails the turn"):
    supervised:
      val process = new FakePipedCliProcess()
      process.enqueueStdout(
        """{"type":"system","subtype":"init","session_id":"abc","model":"grok-4.7"}"""
      )
      process.enqueueStdout(
        """{"type":"result","subtype":"error_max_structured_output_retries","is_error":true}"""
      )
      val live = turn(process)
      assertEquals(live.events.toList, Nil)
      val error = intercept[AgentTurnFailed](live.awaitResult())
      assert(error.getMessage.contains("ended unsuccessfully"), error)

  test("a turn with no assistant message answers with the result's text"):
    supervised:
      val process = new FakePipedCliProcess()
      process.enqueueStdout(
        """{"type":"system","subtype":"init","session_id":"abc","model":"grok-4.7"}"""
      )
      process.enqueueStdout(
        """{"type":"result","subtype":"success","is_error":false,"result":"X"}"""
      )
      process.closeStdout()
      process.closeStderr()
      val live = turn(process)
      val _ = live.events.toList
      assertEquals(live.awaitResult().toOption.get.output, "X")

  test("a success result without an init event fails the turn"):
    supervised:
      val process = new FakePipedCliProcess()
      process.enqueueStdout(
        """{"type":"result","subtype":"success","is_error":false,"result":"X"}"""
      )
      process.closeStdout()
      process.closeStderr()
      val live = turn(process)
      val _ = live.events.toList
      val error = intercept[AgentTurnFailed](live.awaitResult())
      assert(
        error.getMessage.contains(
          "grok finished without an init event's session id"
        ),
        error
      )
