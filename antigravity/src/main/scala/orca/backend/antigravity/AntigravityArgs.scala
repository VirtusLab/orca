package orca.backend.antigravity

import orca.backend.CliArgs
import orca.agents.{
  AgentConfig,
  BackendTag,
  WireSessionId,
  AutoApprove,
  Enforcement,
  EnforcementCell,
  ToolSet,
  TurnDispatch
}

/** Maps `AgentConfig` fields to `agy` flags (ADR 0027). The prompt goes to
  * stdin as one `streamjson.OutboundMessage.user` line, not on argv;
  * `systemPrompt` is folded into it by the backend, since agy has no
  * system-prompt flag. cwd is set on the process spawn.
  */
private[antigravity] object AntigravityArgs:

  /** A turn that opens a conversation. `effort` is the wire value for
    * `--effort`; `outputSchema` is the JSON Schema the final reply must match.
    */
  def headless(
      config: AgentConfig,
      effort: Option[String],
      outputSchema: Option[String]
  ): Seq[String] =
    Seq(
      "agy",
      "--input-format",
      "stream-json",
      "--output-format",
      "stream-json"
    ) ++
      CliArgs.modelArgs(config) ++
      effortArgs(config, effort) ++
      CliArgs.flag("--json-schema", outputSchema)(identity) ++
      approvalWiring(config.tools, config.autoApprove).args

  /** A turn that continues `conversationId`, the `conversation_id` of an
    * earlier turn's `init` event. Takes the same tool flags as [[headless]]:
    * agy applies the invocation's permissions, not the conversation's.
    */
  def resume(
      conversationId: WireSessionId[BackendTag.Antigravity.type],
      config: AgentConfig,
      effort: Option[String],
      outputSchema: Option[String]
  ): Seq[String] =
    headless(config, effort, outputSchema) ++
      Seq("--conversation", conversationId.value)

  /** agy fails a turn whose `--model` names an effort and also gets `--effort`,
    * so the model id's suffix wins.
    */
  private def effortArgs(
      config: AgentConfig,
      effort: Option[String]
  ): Seq[String] =
    if config.model.exists(AntigravityModels.carriesEffort) then Seq.empty
    else CliArgs.flag("--effort", effort)(identity)

  /** `deny` holds the rules the turn runs under; none means every permission is
    * skipped.
    */
  private case class ApprovalWiring(deny: Seq[String], cell: EnforcementCell):
    def args: Seq[String] =
      if deny.isEmpty then SkipPermissions else denySettings(deny)

  // Deny rules need the `name(*)` form: agy accepts a bare name and ignores it.
  private val DenyWrites: Seq[String] = Seq("write_file(*)", "command(*)")
  private val DenyReadUrl: String = "read_url(*)"
  private val DenyReads: String = "read_file(*)"
  private val DenyMcp: String = "mcp(*)"

  /** Rules held under `always-proceed`, so nothing outside them is soft-denied:
    * a soft denial ends a headless turn with an empty answer.
    */
  private def denySettings(rules: Seq[String]): Seq[String] =
    val quoted = rules.map(r => s"\"$r\"").mkString(",")
    Seq(
      "--settings",
      s"""{"toolPermission":"always-proceed","permissions":{"deny":[$quoted]}}"""
    )

  /** Whether the flags for `tools` let an MCP call run. agy has no way to
    * exempt one server from an `mcp(*)` deny rule.
    */
  def runsMcp(tools: ToolSet, autoApprove: AutoApprove): Boolean =
    !approvalWiring(tools, autoApprove).deny.contains(DenyMcp)

  private val SkipPermissions: Seq[String] =
    Seq("--dangerously-skip-permissions")

  /** Maps [[AgentConfig.tools]] to agy's permission flags, and classifies how
    * strongly they hold.
    */
  private def approvalWiring(
      tools: ToolSet,
      autoApprove: AutoApprove
  ): ApprovalWiring =
    tools match
      case ToolSet.ReadOnly =>
        ApprovalWiring(
          DenyWrites :+ DenyReadUrl :+ DenyMcp,
          EnforcementCell(
            Enforcement.Hard,
            "deny rules `write_file(*)`, `command(*)` and `mcp(*)` blocked edits, writes, shell and MCP tools from the workspace's `.agents/mcp_config.json`, subagents included (agy 1.5.32, measured 2026-12-16); `search_web` stays callable, since no rule denies it"
          )
        )
      case ToolSet.NetworkOnly =>
        ApprovalWiring(
          DenyWrites :+ DenyMcp,
          EnforcementCell(
            Enforcement.Hard,
            "deny rules `write_file(*)`, `command(*)` and `mcp(*)` blocked edits, writes, shell and MCP tools from the workspace's `.agents/mcp_config.json`, subagents included (agy 1.5.32, measured 2026-12-16); `search_web` is the network grant"
          )
        )
      case ToolSet.NoTools =>
        ApprovalWiring(
          DenyReads +: DenyWrites :+ DenyReadUrl :+ DenyMcp,
          EnforcementCell(
            Enforcement.PromptOnly,
            "deny rules blocked reads, writes, shell and MCP tools (agy 1.5.32, measured 2026-12-16), but no setting removes tools: `search_web` and subagent orchestration stay callable, so only the prompt withholds tool calls"
          )
        )
      case ToolSet.Full =>
        autoApprove match
          case AutoApprove.All =>
            ApprovalWiring(
              Seq.empty,
              EnforcementCell(
                Enforcement.Hard,
                "`--dangerously-skip-permissions` (`always-proceed`) ran every tool (agy 1.5.32, measured 2026-12-16)"
              )
            )
          case AutoApprove.Only(_) =>
            ApprovalWiring(
              Seq.empty,
              EnforcementCell(
                Enforcement.Ignored,
                "an allow list needs `request-review`, where every unlisted tool ends a headless turn with an empty answer and workspace writes are never gated (agy 1.5.32, measured 2026-12-16), so any `Only` set is widened to `--dangerously-skip-permissions`"
              )
            )

  /** How strongly agy enforces each `(tools, autoApprove)` combination — see
    * [[approvalWiring]], which derives this from the same match that builds the
    * flags.
    */
  def enforcementCell(
      tools: ToolSet,
      autoApprove: AutoApprove,
      dispatch: TurnDispatch
  ): EnforcementCell = dispatch match
    // Same either way: agy applies the invocation's permission settings to a
    // resumed conversation (measured, ADR 0027 §4).
    case TurnDispatch.Fresh | TurnDispatch.Resumed =>
      approvalWiring(tools, autoApprove).cell
