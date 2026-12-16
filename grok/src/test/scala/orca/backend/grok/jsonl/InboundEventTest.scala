package orca.backend.grok.jsonl

class InboundEventTest extends munit.FunSuite:

  test("init carries the session id and model"):
    assertEquals(
      InboundEvent.parse(
        """{"type":"system","subtype":"init","apiKeySource":"login","cwd":"/repo","session_id":"abc","model":"grok-4.7","permissionMode":"default"}"""
      ),
      InboundEvent.Init("abc", Some("grok-4.7"))
    )

  test("init drops the unknown model"):
    assertEquals(
      InboundEvent.parse(
        """{"type":"system","subtype":"init","apiKeySource":"login","cwd":"/repo","session_id":"abc","model":"unknown","permissionMode":"default"}"""
      ),
      InboundEvent.Init("abc", None)
    )

  test("a thinking delta carries its text"):
    assertEquals(
      InboundEvent.parse(
        """{"type":"thinking","subtype":"delta","text":"The","session_id":"abc","timestamp_ms":1}"""
      ),
      InboundEvent.ThinkingDelta("The")
    )

  test("an assistant message keeps its text blocks only"):
    assertEquals(
      InboundEvent.parse(
        """{"type":"assistant","message":{"role":"assistant","content":[{"type":"future","text":"ignore"},{"type":"text","text":"answer"}]},"session_id":"abc"}"""
      ),
      InboundEvent.AssistantText("answer")
    )

  test("a read tool is named after its tool_call key"):
    val line =
      """{"type":"tool_call","subtype":"started","call_id":"c1","tool_call":{"readToolCall":{"args":{"path":"/repo/a.txt"}},"startedAtMs":"1"},"session_id":"abc"}"""
    assertEquals(
      InboundEvent.parse(line),
      InboundEvent.ToolStarted("read", line)
    )

  test("a function tool is named by its name field"):
    val line =
      """{"type":"tool_call","subtype":"started","call_id":"c1","tool_call":{"function":{"name":"web_fetch","arguments":"{}"},"startedAtMs":"1"},"session_id":"abc"}"""
    assertEquals(
      InboundEvent.parse(line),
      InboundEvent.ToolStarted("web_fetch", line)
    )

  test("a completed tool with a success result is ok"):
    val line =
      """{"type":"tool_call","subtype":"completed","call_id":"c1","tool_call":{"shellToolCall":{"args":{"command":"cp b.txt d.txt"},"result":{"success":{"command":"cp b.txt d.txt","outputTruncated":false,"outputTotalBytes":"0"},"isBackground":false}},"startedAtMs":"1","completedAtMs":"2"},"session_id":"abc"}"""
    assertEquals(
      InboundEvent.parse(line),
      InboundEvent.ToolCompleted("shell", ok = true, line)
    )

  test("a refused shell command is not ok"):
    val line =
      """{"type":"tool_call","subtype":"completed","call_id":"c1","tool_call":{"shellToolCall":{"args":{"command":"echo y > c.txt"},"result":{"spawnError":{"command":"echo y > c.txt","error":"No one can approve this action in a non-interactive session, so it was not run. Do not retry it."}}},"startedAtMs":"1","completedAtMs":"2"},"session_id":"abc"}"""
    assertEquals(
      InboundEvent.parse(line),
      InboundEvent.ToolCompleted("shell", ok = false, line)
    )

  test("a tool_call naming no tool is a parse failure"):
    intercept[IllegalArgumentException](
      InboundEvent.parse(
        """{"type":"tool_call","subtype":"started","call_id":"c1","tool_call":{"startedAtMs":"1"}}"""
      )
    )

  test("a success result's usage keeps fresh input apart from the cache"):
    val InboundEvent.Result(text, Some(usage), success) = InboundEvent.parse(
      """{"type":"result","subtype":"success","is_error":false,"result":"OK","session_id":"abc","usage":{"inputTokens":30,"outputTokens":7,"cacheReadTokens":60,"cacheWriteTokens":10,"reasoningTokens":3}}"""
    ): @unchecked
    assertEquals(text, Some("OK"))
    assert(success)
    assertEquals(usage.freshInputTokens, 30L)
    assertEquals(usage.cacheReadInputTokens, 60L)
    assertEquals(usage.cacheWriteInputTokens, 10L)
    assertEquals(usage.outputTokens, 7L)
    assertEquals(usage.reasoningOutputTokens, 3L)
    assertEquals(usage.cost, None)

  test("a success result flagged is_error is not a success"):
    val InboundEvent.Result(_, _, success) = InboundEvent.parse(
      """{"type":"result","subtype":"success","is_error":true}"""
    ): @unchecked
    assert(!success)

  test("an error subtype without is_error is not a success"):
    val InboundEvent.Result(_, _, success) = InboundEvent.parse(
      """{"type":"result","subtype":"error_max_structured_output_retries"}"""
    ): @unchecked
    assert(!success)

  test("an unknown event is ignored"):
    assertEquals(
      InboundEvent.parse(
        """{"type":"retry","subtype":"starting","attempt":1}"""
      ),
      InboundEvent.Ignored("retry/starting")
    )
