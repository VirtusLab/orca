package orca.backend.opencode

import com.github.plokhotnyuk.jsoniter_scala.core.{
  readFromString,
  writeToString
}
import orca.agents.Model
import orca.backend.opencode.OpencodeApi.*

/** Shapes follow opencode 2.5.1's OpenAPI document. */
class OpencodeApiTest extends munit.FunSuite:

  test("ModelRef omits an absent variant"):
    assertEquals(
      writeToString(ModelRef("anthropic", "claude-haiku-5-5", None)),
      """{"providerID":"anthropic","id":"claude-haiku-5-5"}"""
    )

  test("a form reply maps field keys to answers"):
    assertEquals(
      writeToString(FormReplyBody(Map("q0" -> "Blue"))),
      """{"answer":{"q0":"Blue"}}"""
    )

  test("permission decisions serialise in lowercase"):
    assertEquals(
      List(PermissionDecision.Once, PermissionDecision.Reject)
        .map(d => writeToString(PermissionReplyBody(d))),
      List("""{"decision":"once"}""", """{"decision":"reject"}""")
    )

  test("permission rule effects serialise in lowercase"):
    assertEquals(
      writeToString(
        SessionPermissionsBody(
          List(
            PermissionRule("*", "*", PermissionEffect.Deny),
            PermissionRule("read", "*", PermissionEffect.Allow)
          )
        )
      ),
      """{"permissions":[{"action":"*","resource":"*","effect":"deny"},{"action":"read","resource":"*","effect":"allow"}]}"""
    )

  test("SessionCreated reads the server-allocated id"):
    assertEquals(
      readFromString[SessionCreated](
        """{"data":{"id":"ses_X","projectID":"p","cost":0,"location":{"directory":"/w"}}}"""
      ).data.id,
      "ses_X"
    )

  test("DefaultModel reads the provider and id into a model"):
    assertEquals(
      readFromString[DefaultModel](
        """{"data":{"id":"haiku","providerID":"claude-agent","name":"Haiku"}}"""
      ).data.map(_.toModel),
      Some(Model("claude-agent/haiku"))
    )

  test("DefaultModel reads a null data as no default"):
    assertEquals(
      readFromString[DefaultModel](
        """{"location":{"directory":"/w"},"data":null}"""
      ).data,
      None
    )
