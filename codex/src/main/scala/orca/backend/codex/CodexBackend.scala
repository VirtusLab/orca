package orca.backend.codex

import orca.agents.{
  Model,
  AutoApprove,
  BackendTag,
  EnforcementCell,
  StructuredOutputMode,
  ToolSet,
  TurnDispatch
}
import orca.backend.{
  AskUserChannel,
  LiveTurn,
  TurnRequest,
  Dispatch,
  AgentBackend,
  IdScheme,
  SessionSupport,
  SubprocessSpawn,
  SystemPromptComposer
}
import orca.backend.mcp.{AskUserMcpServer, AskUserSession}
import orca.effect.{FileSystem, Host, Processes}
import orca.subprocess.{CliRunner, PipedCliProcess}
import orca.concurrency.defaultBufferCapacity
import orca.prelude.catching
import ox.{Ox, ResourceScope}

/** Codex backend. Both autonomous and interactive paths drive `codex exec
  * --json` over stdio: stdout JSONL is parsed into [[InboundEvent]]s, and the
  * assistant message preceding `turn.completed` becomes the result. See
  * [[../../../adr/0007-codex-exec-jsonl-driver.md ADR 0007]] for the shape of
  * the protocol and the rationale for not using the experimental WebSocket
  * app-server.
  *
  * Both modes wrap the subprocess in a [[CodexTurn]]. Multi-turn: subsequent
  * `runAutonomous` / `runInteractive` calls with the same session id route
  * through `codex exec resume <server-id>` via [[sessions]]
  * ([[IdScheme.ServerMinted]]).
  *
  * Interactive calls additionally stand up an `ask_user` MCP host bridge
  * ([[AskUserMcpServer]]) on an ephemeral port and register it with codex via
  * the top-level `-c mcp_servers.orca.url=…` config override, so the agent can
  * call `ask_user` to surface a clarifying question to the user. Autonomous
  * calls skip the bridge entirely.
  */
private[orca] class CodexBackend(
    cli: CliRunner,
    /** [[CodexBackend.rolloutProbe]] in production. */
    sessionProbe: String -> FileSystem ?-> Boolean,
    /** Fixed at construction; every spawn (`open`) runs in this directory. */
    override val workDir: os.Path
) extends AgentBackend[BackendTag.Codex.type]:

  val tag: BackendTag.Codex.type = BackendTag.Codex

  export CodexArgs.enforcementCell

  /** `--output-schema` constrains the FINAL MESSAGE text — the reply text is
    * still the JSON value orca parses; there is no structured-output tool.
    * Probed against codex-cli 0.145.0 (2026-08-09): `codex exec --json
    * --output-schema` answered a bare question with the JSON as its
    * `agent_message` text. Only the fresh turn carries the flag —
    * [[CodexArgs.execResume]] leaves it off — so the prompt keeps the raw-JSON
    * contract for every turn.
    */
  override def structuredOutputMode: StructuredOutputMode =
    StructuredOutputMode.RawText

  def cheapModel(leading: Option[Model]): Option[Model] =
    Some(CodexModels.Luna)

  /** The sole session handle. [[IdScheme.ServerMinted]]: the client-allocated
    * id (the UUID the caller passes around) maps to codex's server-allocated
    * thread id (learned from `thread.started`), so subsequent calls dispatch
    * through `codex exec resume <server-id>`.
    */
  val sessions: SessionSupport[BackendTag.Codex.type] =
    SessionSupport.durable(IdScheme.ServerMinted, id => sessionProbe(id))

  /** Spawn `codex exec --json` (fresh) or `codex exec resume <server-id>`
    * (continuation), per `dispatch`, and wrap the process in a live
    * [[CodexTurn]]. On a fresh spawn the post-drain commit records the
    * client→server mapping.
    *
    * `Interactive` mode wires the MCP `ask_user` tool: stand up the bridge +
    * Netty server, hand its URL to `CodexArgs` for the `-c mcp_servers.orca`
    * override, fold the system-prompt hint into the user prompt (codex has no
    * `--append-system-prompt`), and hand the bridge to `CodexTurn` to surface
    * `UserQuestion` events. `Autonomous` skips all of it. The server and the
    * schema file are released when the turn scope ends.
    */
  override protected[orca] def open(
      turn: TurnRequest[BackendTag.Codex.type]
  )(using Ox, Host): LiveTurn[BackendTag.Codex.type] =
    import turn.*
    val schemaFile = writeSchemaIfPresent(outputSchema)
    val askUser: Option[AskUserSession] =
      Option.when(mode.isInteractive)(AskUserSession.allocate())
    // codex `exec` has no `--system-prompt` flag (it picks up `AGENTS.md`
    // files for static instructions), so fold the composed system prompt into
    // the user prompt.
    val finalPrompt = SystemPromptComposer.foldIntoPrompt(
      config,
      prompt,
      extraHint = Option.when(askUser.isDefined)(AskUserMcpServer.Hint)
    )
    SubprocessSpawn.open("codex", events) {
      val mcpUrl = askUser.map(_.server.url)
      val args = dispatch match
        case Dispatch.Resume(serverId, _) =>
          CodexArgs.execResume(serverId, config, mcpServerUrl = mcpUrl)
        case Dispatch.Fresh(_) =>
          CodexArgs.exec(config, schemaFile, workDir, mcpServerUrl = mcpUrl)
      cli.spawnPiped(args, cwd = workDir)
    } { process =>
      sendPrompt(process, finalPrompt)
      CodexTurn(
        process,
        openingPrompt = mode.openingPrompt,
        outputSchema = outputSchema,
        askUser =
          askUser.fold(AskUserChannel.Unavailable)(AskUserChannel.Mcp(_)),
        configuredModel = config.model
      )
    }

  /** Writes the prompt to codex's stdin and closes it: codex reads the prompt
    * up to EOF, and stdin rather than argv because Linux caps one argv string
    * at 128 KiB.
    */
  private def sendPrompt(process: PipedCliProcess, prompt: String)(using
      Processes
  ): Unit =
    // codex exits on a startup error (a bad flag) without reading stdin, so the
    // write fails with a broken pipe (probed 2026-12-16, codex-cli 0.178.0).
    // Swallowing it lets the turn report the exit code and stderr.
    val sent =
      process
        .writeLine(prompt)
        .catching[java.io.IOException]
        .map: _ =>
          process.closeStdin()
    sent match
      case Right(()) => ()
      case Left(_)   => ()

  /** Write the `--output-schema` payload (if any) to a unique temp file OUTSIDE
    * the working tree — never `workDir` — so it can't race a concurrent
    * structured call (the reviewer fan-out) or get swept into a flow's `git add
    * -A`. Removed when the turn scope ends.
    */
  private def writeSchemaIfPresent(schema: Option[String])(using
      scope: ResourceScope,
      fs: FileSystem
  ): Option[os.Path] =
    schema.map: body =>
      fs.tempFile(
        body,
        prefix = "orca-codex-schema-",
        suffix = ".json"
      )

private[orca] object CodexBackend:

  /** Codex's threads are server-side and durable: the probe looks under
    * `sessionsDir` for a file matching `rollout-*-<server-id>.jsonl` (the
    * caller's stable id never appears in a rollout filename).
    *
    * `false` results whenever no server id is mapped — including one that
    * failed the [[orca.agents.SessionId.isSafe]] guard (blocks regex injection;
    * e.g. `.*` would match every rollout file), the map not yet rehydrated, or
    * the sessions dir missing.
    *
    * Some machines' codex uses SQLite (`~/.codex/state_5.sqlite`) instead of
    * `rollout-*.jsonl`; with no matching files the probe returns `false` →
    * re-seed, always safe.
    */
  def rolloutProbe(sessionsDir: os.Path): String -> FileSystem ?-> Boolean =
    id =>
      val fs = summon[FileSystem]
      fs.exists(sessionsDir) && fs
        .findFile(
          sessionsDir,
          p => p.last.startsWith("rollout-") && p.last.endsWith(s"-$id.jsonl")
        )
        .nonEmpty
