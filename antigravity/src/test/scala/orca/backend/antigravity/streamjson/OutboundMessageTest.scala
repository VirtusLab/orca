package orca.backend.antigravity.streamjson

class OutboundMessageTest extends munit.FunSuite:

  test("user renders the prompt as one escaped user event"):
    assertEquals(
      OutboundMessage.user("say \"hi\"\nthen stop"),
      """{"event":"user","message":{"content":"say \"hi\"\nthen stop"}}"""
    )
