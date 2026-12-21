package orca.backend.antigravity

import orca.backend.CliArgs
import orca.agents.{
  AgentConfig,
  BackendTag,
  EffortSupport,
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

  /** A turn that opens a conversation. `outputSchema` is the JSON Schema the
    * final reply must match.
    */
  def headless(
      config: AgentConfig,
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
      effortArgs(config) ++
      CliArgs.flag("--json-schema", outputSchema)(identity) ++
      approvalWiring(config.tools, config.autoApprove).args

  /** A turn that continues `conversationId`, the `conversation_id` of an
    * earlier turn's `init` event. Takes the same tool flags as [[headless]]:
    * agy applies the invocation's permissions, not the conversation's.
    */
  def resume(
      conversationId: WireSessionId[BackendTag.Antigravity.type],
      config: AgentConfig,
      outputSchema: Option[String]
  ): Seq[String] =
    headless(config, outputSchema = outputSchema) ++
      Seq("--conversation", conversationId.value)

  /** agy fails a turn whose `--model` names an effort and also gets `--effort`,
    * so the model id's suffix wins.
    */
  private def effortArgs(config: AgentConfig): Seq[String] =
    if config.model.exists(AntigravityModels.carriesEffort) then Seq.empty
    else CliArgs.flag("--effort", config.effort)(EffortSupport.antigravity.wire)

  /** The permission flags a turn runs under. */
  private enum Permissions:
    /** `--dangerously-skip-permissions`: every tool runs. */
    case SkipAll

    /** `always-proceed` with `rules` denied. */
    case Deny(rules: Seq[String])

  private case class ApprovalWiring(
      permissions: Permissions,
      cell: EnforcementCell
  ):
    def args: Seq[String] = permissions match
      case Permissions.SkipAll     => SkipPermissions
      case Permissions.Deny(rules) => denySettings(rules)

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
    approvalWiring(tools, autoApprove).permissions match
      case Permissions.SkipAll     => true
      case Permissions.Deny(rules) => !rules.contains(DenyMcp)

  private val SkipPermissions: Seq[String] =
    Seq("--dangerously-skip-permissions")

  private val UnmeasuredTools: String =
    "deny rules `write_file(*)`, `command(*)` and `mcp(*)` blocked edits, writes, shell and MCP calls, subagents included (agy 1.5.32, measured 2026-12-16), but no setting removes tools: whether `schedule`, `run_workflow`, `swarm`, `manage_task` and `send_message` can write or run commands outside those rules, and whether agy launches a workspace MCP server's command at startup, is unmeasured, so only the prompt is relied on"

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
          Permissions.Deny(DenyWrites :+ DenyReadUrl :+ DenyMcp),
          EnforcementCell(
            Enforcement.PromptOnly,
            UnmeasuredTools
          )
        )
      case ToolSet.NetworkOnly =>
        ApprovalWiring(
          Permissions.Deny(DenyWrites :+ DenyMcp),
          EnforcementCell(
            Enforcement.PromptOnly,
            UnmeasuredTools + "; `search_web` is the network grant"
          )
        )
      case ToolSet.NoTools =>
        ApprovalWiring(
          Permissions.Deny(DenyReads +: DenyWrites :+ DenyReadUrl :+ DenyMcp),
          EnforcementCell(
            Enforcement.PromptOnly,
            "deny rules blocked reads, writes, shell and MCP tools (agy 1.5.32, measured 2026-12-16), but no setting removes tools: `search_web` and subagent orchestration stay callable, so only the prompt withholds tool calls"
          )
        )
      case ToolSet.Full =>
        autoApprove match
          case AutoApprove.All =>
            ApprovalWiring(
              Permissions.SkipAll,
              EnforcementCell(
                Enforcement.Hard,
                "`--dangerously-skip-permissions` (`always-proceed`) ran every tool (agy 1.5.32, measured 2026-12-16)"
              )
            )
          case AutoApprove.Only(_) =>
            ApprovalWiring(
              Permissions.SkipAll,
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
