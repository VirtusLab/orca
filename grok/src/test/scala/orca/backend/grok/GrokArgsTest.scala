package orca.backend.grok

import orca.agents.{
  AgentConfig,
  AutoApprove,
  BackendTag,
  Effort,
  Model,
  ToolSet,
  WireSessionId
}
import orca.backend.{Dispatch, ResumeOrigin}

class GrokArgsTest extends munit.FunSuite:

  private val id = WireSessionId[BackendTag.Grok.type](
    "6f0f1234-5678-4abc-9def-000000000001"
  )
  private val fresh: Dispatch[BackendTag.Grok.type] = Dispatch.Fresh(Some(id))
  private val resumed: Dispatch[BackendTag.Grok.type] =
    Dispatch.Resume(id, ResumeOrigin.ThisAttempt)

  private def args(
      config: AgentConfig,
      dispatch: Dispatch[BackendTag.Grok.type] = fresh
  ): Seq[String] =
    GrokArgs.headless("the prompt", config, dispatch)

  test(
    "a fresh Full turn: the prompt as -p's value, stream-json, -s, always-approve"
  ):
    assertEquals(
      args(AgentConfig()),
      Seq(
        "grok",
        "-p",
        "the prompt",
        "--output-format",
        "stream-json",
        "-s",
        WireSessionId.value(id),
        "--always-approve"
      )
    )

  test("a resumed turn passes --resume instead of -s"):
    val argv = args(AgentConfig(), resumed)
    assert(argv.containsSlice(Seq("--resume", WireSessionId.value(id))))
    assert(!argv.contains("-s"))

  test("model and effort are passed through"):
    val argv =
      args(
        AgentConfig(model = Some(Model("grok-4.7")), effort = Some(Effort.Low))
      )
    assert(argv.containsSlice(Seq("--model", "grok-4.7")))
    assert(argv.containsSlice(Seq("--effort", "low")))

  test("Effort.Off is --effort none"):
    val argv = args(AgentConfig(effort = Some(Effort.Off)))
    assert(argv.containsSlice(Seq("--effort", "none")))

  test("ReadOnly removes the edit tools, gates the shell and disables the web"):
    val argv = args(AgentConfig(tools = ToolSet.ReadOnly))
    assert(argv.containsSlice(Seq("--permission-mode", "dontAsk")))
    assert(
      argv.containsSlice(Seq("--disallowed-tools", "search_replace,write"))
    )
    assert(argv.contains("--disable-web-search"))
    assert(!argv.contains("--always-approve"))

  test("NetworkOnly keeps the web and approves WebFetch"):
    val argv = args(AgentConfig(tools = ToolSet.NetworkOnly))
    assert(argv.containsSlice(Seq("--permission-mode", "dontAsk")))
    assert(
      argv.containsSlice(Seq("--disallowed-tools", "search_replace,write"))
    )
    assert(argv.containsSlice(Seq("--allow", "WebFetch")))
    assert(!argv.contains("--disable-web-search"))
    assert(!argv.contains("--always-approve"))

  test("NoTools applies ReadOnly's gate"):
    val argv = args(AgentConfig(tools = ToolSet.NoTools))
    assert(argv.containsSlice(Seq("--permission-mode", "dontAsk")))
    assert(
      argv.containsSlice(Seq("--disallowed-tools", "search_replace,write"))
    )
    assert(argv.contains("--disable-web-search"))
    assert(!argv.contains("--always-approve"))

  test("a resumed ReadOnly turn re-emits the gate"):
    val argv = args(AgentConfig(tools = ToolSet.ReadOnly), resumed)
    assert(argv.containsSlice(Seq("--permission-mode", "dontAsk")))

  test("AutoApprove.Only widens to --always-approve"):
    val argv = args(AgentConfig(autoApprove = AutoApprove.Only(Set("Bash"))))
    assert(argv.contains("--always-approve"))
