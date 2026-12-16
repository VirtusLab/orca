package orca.backend.opencode

import orca.backend.{TurnMode, SystemPromptComposer}
import orca.agents.{
  AgentConfig,
  AutoApprove,
  Effort,
  EffortSupport,
  Enforcement,
  EnforcementCell,
  Model,
  ToolSet,
  TurnDispatch
}
import orca.backend.opencode.OpencodeApi.{
  ModelRef,
  PermissionEffect,
  PermissionRule
}

/** Maps an [[orca.agents.AgentConfig]] onto OpenCode 2.x's wire shapes: the
  * `serve` launch argv, the session's permission rules, its model, and the
  * prompt text (ADR 0014).
  *
  * opencode 2.x's prompt carries only text, so the tool gate and the model are
  * set on the session before each turn, and the system prompt is folded into
  * the prompt. `autoApprove` is not encoded at all — see [[enforcementCell]].
  */
private[opencode] object OpencodeArgs:

  /** `opencode serve` launch args: the `launcher` prefix followed by `serve …`.
    * Port 0 = an OS-assigned free port (read back from the server's "listening
    * on …" line). `--pure` is deliberately omitted so the spawned server
    * inherits the user's configured providers.
    */
  def serve(
      launcher: OpencodeLauncher = OpencodeLauncher.default,
      port: Int = 0
  ): Seq[String] =
    launcher.prefix ++
      Seq("serve", "--port", port.toString, "--log-level", "warn")

  /** The prompt text: the composed system prompt folded in, on every turn. */
  def prompt(config: AgentConfig, prompt: String): String =
    SystemPromptComposer.foldIntoPrompt(config, prompt)

  /** The model to switch the session to, or `None` to keep the session's. An
    * effort without a model applies to `defaultModel`, which is looked up only
    * then.
    */
  def model(
      config: AgentConfig,
      defaultModel: => Option[Model]
  ): Option[ModelRef] =
    config.effort match
      case None         => config.model.map(toModelRef(_, None))
      case Some(effort) =>
        config.model
          .orElse(defaultModel)
          .map(toModelRef(_, Some(effort)))

  private def toModelRef(model: Model, effort: Option[Effort]): ModelRef =
    val (provider, id) = OpencodeModel.split(model)
    ModelRef(provider, id, effort.map(EffortSupport.opencode.wire))

  private def rule(action: String, effect: String): PermissionRule =
    PermissionRule(action, "*", effect)

  /** Tools a `ReadOnly` turn keeps after denying everything else. */
  private val readTools: List[String] = List("read", "grep", "glob")

  /** Tools a `NetworkOnly` turn adds to [[readTools]]. */
  private val networkTools: List[String] = List("webfetch", "websearch")

  private val denyAll: PermissionRule = rule("*", PermissionEffect.Deny)

  /** The rules a tier sets on the session and the guarantee they achieve. The
    * `question` rule is not here: it follows the [[orca.backend.TurnMode]], not
    * the tier.
    */
  private case class TierWiring(
      rules: List[PermissionRule],
      cell: EnforcementCell
  )

  /** Maps [[AgentConfig.tools]] to the session's permission rules, and
    * classifies how strongly they hold. A denied tool is not offered to the
    * model (opencode 2.5.1, probed 2026-12-16).
    */
  private def tierWiring(
      tools: ToolSet,
      autoApprove: AutoApprove
  ): TierWiring =
    tools match
      case ToolSet.ReadOnly =>
        TierWiring(
          denyAll :: readTools.map(rule(_, PermissionEffect.Allow)),
          EnforcementCell(
            Enforcement.Hard,
            "the session's permission rules deny every tool, then allow `read`, `grep` and `glob`, so the server offers only those"
          )
        )
      case ToolSet.NetworkOnly =>
        TierWiring(
          denyAll :: (readTools ++ networkTools).map(
            rule(_, PermissionEffect.Allow)
          ),
          EnforcementCell(
            Enforcement.Hard,
            "the session's permission rules deny every tool, then allow `read`, `grep`, `glob`, `webfetch` and `websearch`, so the turn reads the web but has no `shell` to run `gh`"
          )
        )
      case ToolSet.NoTools =>
        TierWiring(
          List(denyAll),
          EnforcementCell(
            Enforcement.Hard,
            "the session's permission rules deny `*`, which matches every built-in and MCP tool, so the server offers none"
          )
        )
      case ToolSet.Full =>
        autoApprove match
          case AutoApprove.All | AutoApprove.Only(_) =>
            TierWiring(
              Nil,
              EnforcementCell(
                Enforcement.Ignored,
                "the approval policy is whatever the user's `opencode` agent config answers a `permission.asked` with, outside orca's control (ADR 0014 risk)"
              )
            )

  /** The session's permission rules for one turn: the tier's, then the
    * `question` tool allowed on an interactive turn (a restricted tier denies
    * it with everything else) and denied on an autonomous one, where nobody can
    * answer.
    */
  def permissions(config: AgentConfig, mode: TurnMode): List[PermissionRule] =
    val question =
      if mode.isInteractive then PermissionEffect.Allow
      else PermissionEffect.Deny
    tierWiring(config.tools, config.autoApprove).rules :+
      rule("question", question)

  /** How strongly opencode enforces each `(tools, autoApprove)` combination —
    * see [[tierWiring]], which derives this from the same match that builds the
    * rules.
    */
  def enforcementCell(
      tools: ToolSet,
      autoApprove: AutoApprove,
      dispatch: TurnDispatch
  ): EnforcementCell = dispatch match
    // Same either way: the rules are set before every turn. Matched rather
    // than ignored so a new dispatch has to answer here.
    case TurnDispatch.Fresh | TurnDispatch.Resumed =>
      tierWiring(tools, autoApprove).cell
