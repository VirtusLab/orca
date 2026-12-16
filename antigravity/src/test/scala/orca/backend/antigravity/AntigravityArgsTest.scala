package orca.backend.antigravity

import orca.agents.{
  AgentConfig,
  Effort,
  WireSessionId,
  AutoApprove,
  Enforcement,
  Model,
  ToolSet,
  TurnDispatch
}

class AntigravityArgsTest extends munit.FunSuite:

  private def headless(
      config: AgentConfig,
      outputSchema: Option[String] = None
  ): Seq[String] =
    AntigravityArgs.headless(config, outputSchema = outputSchema)

  private def settings(deny: String*): Seq[String] =
    Seq(
      "--settings",
      s"""{"toolPermission":"always-proceed","permissions":{"deny":[${deny
          .map(r => s"\"$r\"")
          .mkString(",")}]}}"""
    )

  test("headless reads the prompt from stdin and streams json"):
    val args = headless(AgentConfig())
    assertEquals(
      args.take(5),
      Seq(
        "agy",
        "--input-format",
        "stream-json",
        "--output-format",
        "stream-json"
      )
    )
    assert(!args.contains("-p"), args.toString)

  test("headless passes --model when AgentConfig.model is set"):
    val args = headless(AgentConfig(model = Some(AntigravityModels.Default)))
    assert(
      args.containsSlice(Seq("--model", "gemini-4-hydrogen")),
      args.toString
    )

  test("headless passes --effort for a model without an effort suffix"):
    val args = headless(
      AgentConfig(
        model = Some(AntigravityModels.Default),
        effort = Some(Effort.XHigh)
      )
    )
    assert(args.containsSlice(Seq("--effort", "xhigh")), args.toString)

  Seq("low", "medium", "high", "xhigh").foreach: suffix =>
    test(s"headless drops --effort for a model ending in -$suffix"):
      val model = s"gemini-4-hydrogen-$suffix"
      val args = headless(
        AgentConfig(model = Some(Model(model)), effort = Some(Effort.High))
      )
      assert(args.containsSlice(Seq("--model", model)), args.toString)
      assert(!args.contains("--effort"), args.toString)

  test("headless passes the output schema inline to --json-schema"):
    val schema = """{"type":"object"}"""
    val args = headless(AgentConfig(), outputSchema = Some(schema))
    assert(args.containsSlice(Seq("--json-schema", schema)), args.toString)

  test("resume appends --conversation to the fresh argv"):
    val config =
      AgentConfig(tools = ToolSet.ReadOnly, effort = Some(Effort.High))
    assertEquals(
      AntigravityArgs
        .resume(WireSessionId("conv-1"), config, outputSchema = None),
      headless(config) ++ Seq("--conversation", "conv-1")
    )

  test("ReadOnly denies writes, shell, read_url and mcp"):
    val args = headless(AgentConfig(tools = ToolSet.ReadOnly))
    assert(
      args.containsSlice(
        settings("write_file(*)", "command(*)", "read_url(*)", "mcp(*)")
      ),
      args.toString
    )

  test("NetworkOnly denies writes, shell and mcp"):
    val args = headless(AgentConfig(tools = ToolSet.NetworkOnly))
    assert(
      args.containsSlice(settings("write_file(*)", "command(*)", "mcp(*)")),
      args.toString
    )

  test("NoTools denies reads, writes, shell, read_url and mcp"):
    val args = headless(AgentConfig(tools = ToolSet.NoTools))
    assert(
      args.containsSlice(
        settings(
          "read_file(*)",
          "write_file(*)",
          "command(*)",
          "read_url(*)",
          "mcp(*)"
        )
      ),
      args.toString
    )

  test("Full with AutoApprove.All skips permissions"):
    val args = headless(
      AgentConfig(tools = ToolSet.Full, autoApprove = AutoApprove.All)
    )
    assert(args.contains("--dangerously-skip-permissions"), args.toString)
    assert(!args.contains("--settings"), args.toString)

  test("Full with AutoApprove.Only widens to skipping permissions"):
    val args = headless(
      AgentConfig(
        tools = ToolSet.Full,
        autoApprove = AutoApprove.Only(Set("run_command"))
      )
    )
    assert(args.contains("--dangerously-skip-permissions"), args.toString)

  private val expectedLevels: Seq[(ToolSet, AutoApprove, Enforcement)] = Seq(
    (ToolSet.ReadOnly, AutoApprove.All, Enforcement.PromptOnly),
    (ToolSet.ReadOnly, AutoApprove.Only(Set.empty), Enforcement.PromptOnly),
    (ToolSet.NetworkOnly, AutoApprove.All, Enforcement.PromptOnly),
    (ToolSet.NetworkOnly, AutoApprove.Only(Set.empty), Enforcement.PromptOnly),
    (ToolSet.NoTools, AutoApprove.All, Enforcement.PromptOnly),
    (ToolSet.NoTools, AutoApprove.Only(Set.empty), Enforcement.PromptOnly),
    (ToolSet.Full, AutoApprove.All, Enforcement.Hard),
    (ToolSet.Full, AutoApprove.Only(Set("run_command")), Enforcement.Ignored),
    (ToolSet.Full, AutoApprove.Only(Set.empty), Enforcement.Ignored)
  )

  for
    dispatch <- TurnDispatch.values.toSeq
    (tools, approve, level) <- expectedLevels
  do
    test(s"$tools, $approve on a $dispatch turn is $level"):
      assertEquals(
        AntigravityArgs.enforcementCell(tools, approve, dispatch).level,
        level
      )
