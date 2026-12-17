package orca.backend.codex

import orca.backend.CliArgs
import orca.backend.mcp.AskUserMcpServer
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

/** Maps `AgentConfig` fields to `codex exec` CLI flags. `systemPrompt` is not
  * handled here — codex doesn't accept an `--append-system-prompt` equivalent
  * on `exec`, so the backend folds it into the user prompt before this method
  * runs. `onUnapproved` and `retrySchedule` have no CLI shape and live at the
  * orchestrator layer.
  *
  * codex exec is one-shot: each call processes one prompt and exits. Multi-turn
  * happens via `codex exec resume <thread_id>`. We expose both shapes via
  * [[exec]] / [[execResume]].
  */
private[codex] object CodexArgs:

  /** Single-turn `codex exec --json -` invocation. */
  def exec(
      config: AgentConfig,
      outputSchemaFile: Option[os.Path],
      workDir: os.Path,
      mcpServerUrl: Option[String] = None
  ): Seq[String] =
    val wiring =
      sandboxWiring(config.tools, config.autoApprove, TurnDispatch.Fresh)
    Seq("codex") ++
      mcpServerArgs(mcpServerUrl) ++
      effortArgs(config) ++
      wiring.preSubcommand ++
      Seq("exec", "--json") ++
      wiring.postSubcommand ++
      CliArgs.modelArgs(config) ++
      cwdArgs(workDir) ++
      // codex bails if it can't tell whether cwd is a git repo, a poor fit
      // for tests and one-off invocations against arbitrary directories.
      Seq("--skip-git-repo-check") ++
      outputSchemaArgs(outputSchemaFile) ++
      Seq(StdinPrompt)

  /** Multi-turn continuation: `codex exec resume <id> -`.
    *
    * Three limitations vs. [[exec]]:
    *   - no `--cd / -C`, so cwd is set on the OS process spawn, not the argv.
    *   - `--output-schema` is not passed, so the resumed turn's
    *     structured-output validation falls to the prompt template + post-hoc
    *     parser; the retry-with-corrective-prompt loop in `AgentCall` handles
    *     parse failures.
    *   - rejects `--sandbox <mode>` ("unexpected argument"), which is why the
    *     tier's sandbox is re-applied through [[sandboxWiring]]'s `-c` override
    *     instead.
    *
    * codex also rejects resuming a session started with `--ephemeral`; the
    * backend never passes `--ephemeral`, so resume always finds a rollout.
    */
  def execResume(
      sessionId: WireSessionId[BackendTag.Codex.type],
      config: AgentConfig,
      mcpServerUrl: Option[String] = None
  ): Seq[String] =
    val wiring =
      sandboxWiring(config.tools, config.autoApprove, TurnDispatch.Resumed)
    Seq("codex") ++
      mcpServerArgs(mcpServerUrl) ++
      effortArgs(config) ++
      wiring.preSubcommand ++
      Seq("exec", "resume", "--json", WireSessionId.value(sessionId)) ++
      wiring.postSubcommand ++
      CliArgs.modelArgs(config) ++
      Seq("--skip-git-repo-check") ++
      Seq(StdinPrompt)

  /** The positional prompt argument that makes codex read the prompt from stdin
    * up to EOF, verbatim (probed 2026-12-16, codex-cli 0.178.0).
    */
  private val StdinPrompt: String = "-"

  /** Top-level `-c mcp_servers.<name>.{url,tool_timeout_sec}` overrides, placed
    * BEFORE the subcommand so they land in codex's global-config slot. The URL
    * is wrapped in TOML double-quotes since codex parses `-c` values as TOML.
    *
    * `tool_timeout_sec` extends codex's 60s per-tool default to
    * [[AskUserMcpServer.ToolTimeout]]; without it codex gives up on `ask_user`
    * after 60s and fires a duplicate follow-up.
    *
    * One of three renderings of `AskUserMcpServer.ToolTimeout` (claude JSON ms
    * / codex TOML sec / gemini settings.json ms); keep in sync.
    */
  private def mcpServerArgs(url: Option[String]): Seq[String] =
    url.toSeq.flatMap: u =>
      val timeoutSec = AskUserMcpServer.ToolTimeout.toSeconds
      Seq(
        "-c",
        s"""mcp_servers.${AskUserMcpServer.ServerName}.url="$u"""",
        "-c",
        s"mcp_servers.${AskUserMcpServer.ServerName}.tool_timeout_sec=$timeoutSec"
      )

  /** `model_reasoning_effort` as a global `-c` override, TOML-quoted. */
  private def effortArgs(config: AgentConfig): Seq[String] =
    CliArgs.flag("-c", config.effort): effort =>
      s"""model_reasoning_effort="${EffortSupport.codex.wire(effort)}""""

  private def cwdArgs(workDir: os.Path): Seq[String] =
    Seq("-C", workDir.toString)

  /** codex's structured-output gate. Unlike claude, the schema is passed by
    * file path rather than inline, so the backend writes the schema string to
    * disk first and hands us the resolved path.
    */
  private def outputSchemaArgs(file: Option[os.Path]): Seq[String] =
    CliArgs.flag("--output-schema", file)(_.toString)

  /** codex's flags for one tier, in the two argv slots they occupy, plus the
    * guarantee they achieve.
    *
    * @param preSubcommand
    *   global `-c` overrides, which must precede `exec` for codex to read them
    *   into top-level config.
    * @param postSubcommand
    *   sandbox flags, which go after the subcommand.
    */
  private case class SandboxWiring(
      preSubcommand: Seq[String],
      postSubcommand: Seq[String],
      cell: EnforcementCell
  )

  /** Keeps a sandboxed turn from asking for approval: codex-cli 0.178.0 runs
    * `exec --sandbox <mode>` with `approval: on-request`, and `exec` rejects
    * every request it gets, warning on stderr each turn. With `never` a command
    * the sandbox blocks fails back to the model instead (probed 2026-12-17,
    * codex-cli 0.178.0, fresh and resumed). `exec` has no dedicated flag for
    * it.
    */
  private val NeverAskApproval: Seq[String] =
    Seq("-c", "approval_policy=\"never\"")

  /** The tier's sandbox mode as each dispatch carries it: `--sandbox <mode>`
    * after the subcommand on a fresh turn; on a resumed one, which rejects that
    * flag, the same mode as a global `-c` override — a TOML value, hence the
    * embedded quotes.
    */
  private def sandboxModeArgs(
      mode: String,
      dispatch: TurnDispatch
  ): (Seq[String], Seq[String]) = dispatch match
    case TurnDispatch.Fresh =>
      (NeverAskApproval, Seq("--sandbox", mode))
    case TurnDispatch.Resumed =>
      (NeverAskApproval ++ Seq("-c", s"sandbox_mode=\"$mode\""), Nil)

  /** codex's isolation wiring for one `(tools, autoApprove, dispatch)`: which
    * flags [[exec]] / [[execResume]] emit, and how strongly they hold.
    *
    * codex is the one backend whose enforcement LEVEL depends on the dispatch,
    * in one cell only: a resumed `Full` + [[AutoApprove.Only]] turn keeps
    * whatever sandbox its session was created with. Every other cell holds
    * either way — the read-only tiers re-apply their sandbox per turn and
    * `Full` + [[AutoApprove.All]] re-asserts its bypass flag — and differs
    * across dispatches only in what its rationale can cite.
    *
    * Two probes, both 2026-08-07 against codex-cli 0.145.0, decide the resume
    * arms. A resumed session INHERITS the sandbox it was created with: a
    * flagless resume of a `--full-auto` session wrote a file, while a flagless
    * fresh turn was blocked read-only. Re-applying narrows it back: resuming
    * that session with `-c sandbox_mode="read-only"` blocked the write. Without
    * the re-application a session created `NetworkOnly` and resumed `ReadOnly`
    * (which `Plan.reviewed` does) would keep workspace write.
    *
    * The fresh arms spell `workspace-write` out rather than using
    * `--full-auto`, which the CLI warns is deprecated in favour of exactly that
    * flag. Every sandboxed arm also sets [[NeverAskApproval]].
    */
  private def sandboxWiring(
      tools: ToolSet,
      autoApprove: AutoApprove,
      dispatch: TurnDispatch
  ): SandboxWiring =
    tools match
      case ToolSet.ReadOnly =>
        val (pre, post) = sandboxModeArgs("read-only", dispatch)
        SandboxWiring(
          pre,
          post,
          EnforcementCell(
            Enforcement.Hard,
            "the `read-only` sandbox blocks writes, and a resumed turn re-applies it rather than inheriting the session's (probed 2026-08-07, codex-cli 0.145.0)"
          )
        )
      // codex has no read-only-with-network sandbox, so network costs the tier
      // its `workspace-write` sandbox; the `-c` override turns network on,
      // since workspace-write blocks it by default.
      case ToolSet.NetworkOnly =>
        val network = Seq("-c", "sandbox_workspace_write.network_access=true")
        val (pre, post) = sandboxModeArgs("workspace-write", dispatch)
        SandboxWiring(
          pre ++ network,
          post,
          EnforcementCell(
            Enforcement.PromptOnly,
            "network needs the `workspace-write` sandbox, which also permits writes, so only the prompt withholds edits"
          )
        )
      // codex's CLI can neither remove its shell tool nor drop the user's MCP
      // servers: `-c mcp_servers={}` merges into the configured table rather
      // than replacing it (probed 2026-09-23, codex-cli 0.155.1). The
      // `read-only` sandbox is the closest it gets.
      case ToolSet.NoTools =>
        val (pre, post) = sandboxModeArgs("read-only", dispatch)
        SandboxWiring(
          pre,
          post,
          EnforcementCell(
            Enforcement.PromptOnly,
            "no flag removes codex's shell or the user's MCP servers, so the `read-only` sandbox blocks writes but only the prompt withholds tool calls"
          )
        )
      case ToolSet.Full =>
        autoApprove match
          // The one sandbox flag `exec resume` also accepts, so it rides on
          // both dispatches.
          case AutoApprove.All =>
            SandboxWiring(
              Nil,
              Seq("--dangerously-bypass-approvals-and-sandbox"),
              dispatch match
                case TurnDispatch.Fresh =>
                  EnforcementCell(
                    Enforcement.Hard,
                    "`--dangerously-bypass-approvals-and-sandbox` approves everything, which is what `All` asks for"
                  )
                case TurnDispatch.Resumed =>
                  EnforcementCell(
                    Enforcement.Hard,
                    "`--dangerously-bypass-approvals-and-sandbox` is re-asserted on every resumed turn, and `exec resume --help` lists it (probed 2026-08-07, codex-cli 0.145.0)"
                  )
            )
          // codex has no per-tool CLI allowlist, so the requested subset is
          // approximated by a whole-workspace sandbox — one a resumed turn has
          // no `-c` shape for, leaving it with the session's own.
          case AutoApprove.Only(_) =>
            dispatch match
              case TurnDispatch.Fresh =>
                val (pre, post) = sandboxModeArgs("workspace-write", dispatch)
                SandboxWiring(
                  pre,
                  post,
                  EnforcementCell(
                    Enforcement.SandboxApprox,
                    "no per-tool allowlist, so the requested subset becomes `--sandbox workspace-write`, a whole-sandbox approximation wider than what was asked"
                  )
                )
              case TurnDispatch.Resumed =>
                SandboxWiring(
                  NeverAskApproval,
                  Nil,
                  EnforcementCell(
                    Enforcement.Ignored,
                    "the requested subset has no sandbox of its own to re-apply, so a resumed turn keeps whichever sandbox its session was created with (probed 2026-08-07, codex-cli 0.145.0)"
                  )
                )

  /** How strongly codex enforces each `(tools, autoApprove)` combination on a
    * `dispatch` turn — see [[sandboxWiring]], which derives this from the same
    * match that builds the flags.
    */
  def enforcementCell(
      tools: ToolSet,
      autoApprove: AutoApprove,
      dispatch: TurnDispatch
  ): EnforcementCell = sandboxWiring(tools, autoApprove, dispatch).cell
