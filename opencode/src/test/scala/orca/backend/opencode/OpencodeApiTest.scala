package orca.backend.opencode

import com.github.plokhotnyuk.jsoniter_scala.core.{
  readFromString,
  writeToString
}
import orca.backend.opencode.OpencodeApi.*

/** Shapes follow opencode 2.5.1's OpenAPI document. */
class OpencodeApiTest extends munit.FunSuite:

  test("ModelRef omits an absent variant"):
    assertEquals(
      writeToString(ModelRef("anthropic", "claude-haiku-5-5", None)),
      """{"providerID":"anthropic","id":"claude-haiku-5-5"}"""
    )

  test("reply bodies serialise to the server's expected shape"):
    assertEquals(
      writeToString(FormReplyBody(Map("q0" -> "Blue"))),
      """{"answer":{"q0":"Blue"}}"""
    )
    assertEquals(
      writeToString(PermissionReplyBody(PermissionDecision.Once)),
      """{"decision":"once"}"""
    )

  test("SessionCreated reads the server-allocated id"):
    assertEquals(
      readFromString[SessionCreated](
        """{"data":{"id":"ses_X","projectID":"p","cost":0,"location":{"directory":"/w"}}}"""
      ).data.id,
      "ses_X"
    )

  test("DefaultModel reads a null data as no default"):
    assertEquals(
      readFromString[DefaultModel](
        """{"location":{"directory":"/w"},"data":null}"""
      ).data,
      None
    )
