package orca.backend.opencode

import orca.backend.TurnMode
import orca.agents.{AgentConfig, Effort, Model, ToolSet}
import orca.backend.opencode.OpencodeApi.{
  ModelRef,
  PermissionEffect,
  PermissionRule
}

class OpencodeArgsTest extends munit.FunSuite:

  private val autonomous = TurnMode.Autonomous
  private val interactive = TurnMode.Interactive("display")

  test("serve uses a random port, lowercase warn logs, and no --pure"):
    val args = OpencodeArgs.serve()
    assertEquals(
      args,
      Seq("opencode", "serve", "--port", "0", "--log-level", "warn")
    )
    assert(!args.contains("--pure"))

  test("serve renders an explicit port"):
    assert(OpencodeArgs.serve(port = 4096).containsSlice(Seq("--port", "4096")))

  test("serve prefixes a custom launcher before the serve args"):
    assertEquals(
      OpencodeArgs.serve(OpencodeLauncher.ollama("qwen3-coder")).take(7),
      Seq(
        "ollama",
        "launch",
        "opencode",
        "--model",
        "qwen3-coder",
        "--",
        "serve"
      )
    )

  test("modelRef splits a multi-slash (self-hosted) model on the first / only"):
    assertEquals(
      OpencodeArgs.modelRef(Model("lmstudio/google/gemma-3n"), None),
      ModelRef("lmstudio", "google/gemma-3n", None)
    )

  test("modelRef sends the effort as the variant"):
    assertEquals(
      OpencodeArgs
        .modelRef(Model("anthropic/claude-haiku-5-5"), Some(Effort.High))
        .variant,
      Some("high")
    )

  private def allow(action: String) =
    PermissionRule(action, "*", PermissionEffect.Allow)

  private def deny(action: String) =
    PermissionRule(action, "*", PermissionEffect.Deny)

  private def permissions(tools: ToolSet, mode: TurnMode) =
    OpencodeArgs.permissions(AgentConfig().copy(tools = tools), mode)

  test("a Full autonomous turn only denies the question tool"):
    assertEquals(
      permissions(ToolSet.Full, autonomous),
      List(deny("question"))
    )

  test("an interactive turn allows the question tool"):
    assertEquals(
      permissions(ToolSet.Full, interactive),
      List(allow("question"))
    )

  test("a read-only turn denies every tool but read, grep and glob"):
    assertEquals(
      permissions(ToolSet.ReadOnly, autonomous),
      List(
        deny("*"),
        allow("read"),
        allow("grep"),
        allow("glob"),
        deny("question")
      )
    )

  test("a NetworkOnly turn also allows webfetch and websearch"):
    assertEquals(
      permissions(ToolSet.NetworkOnly, autonomous),
      List(
        deny("*"),
        allow("read"),
        allow("grep"),
        allow("glob"),
        allow("webfetch"),
        allow("websearch"),
        deny("question")
      )
    )

  test("a NoTools turn denies every tool through the * wildcard"):
    assertEquals(
      permissions(ToolSet.NoTools, autonomous),
      List(deny("*"), deny("question"))
    )
