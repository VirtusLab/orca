package orca.backend.opencode

import orca.backend.{TurnMode, SystemPromptComposer}
import orca.agents.{AgentConfig, Effort, Model, ToolSet}
import orca.backend.opencode.OpencodeApi.{ModelRef, PermissionRule}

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

  private def noDefault: Option[Model] = None

  test("model splits a multi-slash (self-hosted) model on the first / only"):
    val config =
      AgentConfig().copy(model = Some(Model("lmstudio/google/gemma-3n")))
    assertEquals(
      OpencodeArgs.model(config, noDefault),
      Some(ModelRef("lmstudio", "google/gemma-3n", None))
    )

  test("model is None when config has none, keeping the session's"):
    assertEquals(OpencodeArgs.model(AgentConfig(), noDefault), None)

  test("model sends the effort as the variant"):
    val config = AgentConfig().copy(
      model = Some(Model("anthropic/claude-haiku-5-5")),
      effort = Some(Effort.High)
    )
    assertEquals(
      OpencodeArgs.model(config, noDefault).flatMap(_.variant),
      Some("high")
    )

  test("an effort without a model applies to the server's default model"):
    val config = AgentConfig().copy(effort = Some(Effort.Low))
    assertEquals(
      OpencodeArgs.model(config, Some(Model("claude-agent/haiku"))),
      Some(ModelRef("claude-agent", "haiku", Some("low")))
    )

  test("the default model is not looked up without an effort"):
    val config =
      AgentConfig().copy(model = Some(Model("anthropic/claude-haiku-5-5")))
    val _ = OpencodeArgs.model(config, fail("looked up the default model"))

  test("prompt folds in the composed system prompt, config included"):
    // Which rules compose is `SystemPromptComposerTest`'s; a non-default
    // config, so the assertion bites if `prompt` hardcoded the default one.
    val text =
      OpencodeArgs.prompt(AgentConfig(systemPrompt = Some("be terse")), "hi")
    assert(text.contains("be terse"), text)
    assert(text.endsWith("hi"), text)
    assert(
      text.contains(SystemPromptComposer.BackgroundWorkAbandonedAtTurnEnd),
      text
    )

  private def rule(action: String, effect: String) =
    PermissionRule(action, "*", effect)

  private def permissions(tools: ToolSet, mode: TurnMode) =
    OpencodeArgs.permissions(AgentConfig().copy(tools = tools), mode)

  test("a Full autonomous turn only denies the question tool"):
    assertEquals(
      permissions(ToolSet.Full, autonomous),
      List(rule("question", "deny"))
    )

  test("an interactive turn allows the question tool"):
    assertEquals(
      permissions(ToolSet.Full, interactive),
      List(rule("question", "allow"))
    )

  test("a read-only turn denies every tool but read, grep and glob"):
    assertEquals(
      permissions(ToolSet.ReadOnly, autonomous),
      List(
        rule("*", "deny"),
        rule("read", "allow"),
        rule("grep", "allow"),
        rule("glob", "allow"),
        rule("question", "deny")
      )
    )

  test("a NetworkOnly turn also allows webfetch and websearch"):
    val rules = permissions(ToolSet.NetworkOnly, autonomous)
    assert(rules.contains(rule("webfetch", "allow")), rules)
    assert(rules.contains(rule("websearch", "allow")), rules)
    assertEquals(rules.head, rule("*", "deny"))

  test("a NoTools turn denies every tool through the * wildcard"):
    assertEquals(
      permissions(ToolSet.NoTools, autonomous),
      List(rule("*", "deny"), rule("question", "deny"))
    )
