package orca.backend.opencode

/** Parse rules the decoder-level [[OpencodeTurnTest]] doesn't reach. */
class OpencodeEventTest extends munit.FunSuite:

  test("unmodelled event types → Ignored"):
    assertEquals(
      OpencodeEvent.parse(
        """{"id":"evt_1","type":"session.usage.updated","data":{"sessionID":"ses_A","cost":0}}"""
      ),
      OpencodeEvent.Ignored
    )

  test("malformed JSON throws"):
    intercept[Exception](OpencodeEvent.parse("not json"))

  test("a tool announced without a name → Ignored"):
    assertEquals(
      OpencodeEvent.parse(
        """{"type":"session.tool.input.started","data":{"sessionID":"ses_A","id":"call_1"}}"""
      ),
      OpencodeEvent.Ignored
    )

  test("a tool announced with an empty name → Ignored"):
    assertEquals(
      OpencodeEvent.parse(
        """{"type":"session.tool.input.started","data":{"sessionID":"ses_A","id":"call_1","name":""}}"""
      ),
      OpencodeEvent.Ignored
    )

  test("a question field without a description is asked by its title"):
    val event = OpencodeEvent.parse(
      """{"type":"form.created","data":{"form":{"id":"frm_1","sessionID":"ses_A","title":"Questions","metadata":{"kind":"question"},"fields":[{"key":"q0","title":"Colour?"}]}}}"""
    )
    assertEquals(
      event,
      OpencodeEvent.QuestionAsked("ses_A", "frm_1", "q0", "Colour?")
    )
