package orca.backend.grok

import orca.agents.{
  AutoApprove,
  BackendTag,
  AgentConfig,
  EffortSupport,
  Enforcement,
  EnforcementCell,
  WireSessionId,
  ToolSet,
  TurnDispatch
}
import orca.backend.{CliArgs, Dispatch}

/** Maps `AgentConfig` to `grok -p <prompt> --output-format stream-json` argv.
  * The prompt is `-p`'s own value, so no later word can be read as a grok
  * command.
  */
private[grok] object GrokArgs:

  def headless(
      prompt: String,
      config: AgentConfig,
      dispatch: Dispatch[BackendTag.Grok.type]
  ): Seq[String] =
    Seq("grok", "-p", prompt, "--output-format", "stream-json") ++
      CliArgs.modelArgs(config) ++
      CliArgs.flag("--effort", config.effort)(EffortSupport.grok.wire) ++
      sessionArgs(dispatch) ++
      permissionWiring(config.tools, config.autoApprove).args

  /** Fresh → `-s <uuid>`, which creates the session under orca's id and refuses
    * one already in use; resume → `--resume <uuid>`.
    */
  private def sessionArgs(
      dispatch: Dispatch[BackendTag.Grok.type]
  ): Seq[String] = dispatch match
    case Dispatch.Fresh(Some(id)) => Seq("-s", WireSessionId.value(id))
    // Unreachable: grok is `IdScheme.ClientClaimed`, which always supplies the
    // claim id on a fresh dispatch.
    case Dispatch.Fresh(None) =>
      throw new IllegalStateException(
        "grok's ClientClaimed scheme must supply a fresh claim id"
      )
    case Dispatch.Resume(id, _) => Seq("--resume", WireSessionId.value(id))

  private case class PermissionWiring(args: Seq[String], cell: EnforcementCell)

  /** The edit tools, by the ids `--disallowed-tools` takes: `search_replace`
    * also removes delete.
    */
  private val EditTools: String = "search_replace,write"

  /** `dontAsk` approves only read-only tools, grok's built-in read-only shell
    * commands and the user's and project's allow rules; a headless turn refuses
    * anything else, and the refusal ends the turn without a `result` line.
    */
  private val Gated: Seq[String] =
    Seq("--permission-mode", "dontAsk", "--disallowed-tools", EditTools)

  private val ReadOnlyCell: EnforcementCell = EnforcementCell(
    Enforcement.Hard,
    s"`--disallowed-tools $EditTools` removes the edit tools and `--permission-mode dontAsk` refuses any shell command outside grok's read-only list (which includes bare `mkdir`/`touch`) unless the user's own allow rules cover it; a refusal ends the turn (probed 2026-12-16, grok 2.0.21)"
  )

  /** Maps [[AgentConfig.tools]] to grok's tool and permission flags, and
    * classifies how strongly they hold.
    */
  private def permissionWiring(
      tools: ToolSet,
      autoApprove: AutoApprove
  ): PermissionWiring =
    tools match
      case ToolSet.ReadOnly =>
        PermissionWiring(Gated :+ "--disable-web-search", ReadOnlyCell)
      case ToolSet.NetworkOnly =>
        PermissionWiring(
          Gated ++ Seq("--allow", "WebFetch"),
          EnforcementCell(
            Enforcement.Hard,
            "as `ReadOnly`, with web search kept and `--allow WebFetch` approving fetches (probed 2026-12-16, grok 2.0.21)"
          )
        )
      case ToolSet.NoTools =>
        PermissionWiring(
          Gated :+ "--disable-web-search",
          EnforcementCell(
            Enforcement.PromptOnly,
            "no flag removes every tool (an empty `--tools` keeps them all), so `ReadOnly`'s gate blocks writes but only the prompt withholds the read tools and grok's read-only shell commands (probed 2026-12-16, grok 2.0.21)"
          )
        )
      case ToolSet.Full =>
        autoApprove match
          case AutoApprove.All =>
            PermissionWiring(
              Seq("--always-approve"),
              EnforcementCell(
                Enforcement.Hard,
                "`--always-approve` runs every tool call, which is what `All` asks for (probed 2026-12-16, grok 2.0.21)"
              )
            )
          case AutoApprove.Only(_) =>
            PermissionWiring(
              Seq("--always-approve"),
              EnforcementCell(
                Enforcement.Ignored,
                "a headless refusal ends the turn, so an allowlist cannot gate a turn that should go on; `Only` widens to `--always-approve` (probed 2026-12-16, grok 2.0.21)"
              )
            )

  def enforcementCell(
      tools: ToolSet,
      autoApprove: AutoApprove,
      dispatch: TurnDispatch
  ): EnforcementCell = dispatch match
    // Same either way: [[headless]] emits the permission flags on `--resume`
    // too.
    case TurnDispatch.Fresh | TurnDispatch.Resumed =>
      permissionWiring(tools, autoApprove).cell
