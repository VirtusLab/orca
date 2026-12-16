package orca.backend.gemini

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
import orca.OrcaFlowException
import orca.backend.mcp.{AskUserMcpServer, AskUserSession}
import orca.effect.Host
import orca.subprocess.CliRunner
import orca.concurrency.defaultBufferCapacity
import orca.prelude.utf8Bytes
import ox.Ox

/** Gemini backend. Both autonomous and interactive paths drive `gemini
  * --output-format stream-json` over stdio: stdout JSONL is parsed into
  * [[orca.backend.gemini.jsonl.InboundEvent]]s, and the accumulated assistant
  * message content becomes the result at the terminal `result` event. See
  * [[../../../adr/0015-gemini-stream-json-driver.md ADR 0015]] for the protocol
  * shape and rationale.
  *
  * Both modes wrap the subprocess in a [[GeminiTurn]]. Multi-turn calls with
  * the same session id route through `gemini --resume <session-id>` via
  * [[sessions]] (an [[IdScheme.ServerMinted]] id learned from the prior turn's
  * `init` event).
  *
  * Interactive calls additionally stand up an `ask_user` MCP host bridge
  * ([[AskUserMcpServer]]) and register it by merging an `mcpServers.orca` entry
  * into a project-local `.gemini/settings.json` ([[GeminiSettings]]) — gemini
  * has no inline `-c` MCP override. The merge is restored when the turn ends.
  * Autonomous calls skip the bridge.
  */
private[orca] class GeminiBackend(
    cli: CliRunner,
    /** Fixed at construction; every spawn runs in this directory. */
    override val workDir: os.Path
) extends AgentBackend[BackendTag.Gemini.type]:

  /** Gemini's sessions are server-side and durable: the client→server map is
    * persisted in the session records (the run's event log,
    * `.orca/cache/runs/<key>/events.jsonl`) and rehydrated on resume. The
    * existence probe looks for the resolved SERVER id in [[GeminiSessionList]]
    * — gemini mints its own id; the caller's stable id never appears there.
    * [[SessionSupport.dispatchFor]] answers `Fresh` when no server id is mapped
    * (including an id rejected by the [[orca.agents.SessionId.isSafe]] guard),
    * or when the probe exits non-zero or throws.
    */
  val tag: BackendTag.Gemini.type = BackendTag.Gemini

  export GeminiArgs.enforcementCell

  /** The gemini CLI has no output-schema flag (see [[runAutonomous]]) —
    * enforcement is prompt-only and the reply text is the JSON value.
    */
  override def structuredOutputMode: StructuredOutputMode =
    StructuredOutputMode.RawText

  def cheapModel(leading: Option[Model]): Option[Model] =
    Some(GeminiModels.Flash)

  /** The sole session handle. [[IdScheme.ServerMinted]]: the client-allocated
    * id maps to gemini's `init`-reported session id, so subsequent calls
    * dispatch through `gemini --resume <server-id>`.
    */
  val sessions: SessionSupport[BackendTag.Gemini.type] =
    SessionSupport.durable(
      IdScheme.ServerMinted,
      id =>
        // gemini keeps sessions per project directory, so this lists only
        // those the spawns in `workDir` can resume.
        val result = cli.run(GeminiSessionList.argv, cwd = workDir)
        result.exitCode == 0 &&
        GeminiSessionList.mentions(result.stdout, id)
    )

  /** Spawn `gemini` (fresh) or `gemini --resume <server-id>` (continuation),
    * send the prompt over stdin, and wrap the process in a [[GeminiTurn]].
    *
    * `Interactive` mode additionally wires the MCP `ask_user` tool: stand up
    * the bridge, merge the server URL into `.gemini/settings.json` (restored
    * when the turn scope ends), and fold the system-prompt hint into the user
    * prompt. `Autonomous` skips all of it.
    */
  override protected[orca] def open(
      turn: TurnRequest[BackendTag.Gemini.type]
  )(using Ox, Host): LiveTurn[BackendTag.Gemini.type] =
    import turn.*
    val askUser: Option[AskUserSession] =
      Option.when(mode.isInteractive):
        val session = AskUserSession.allocate()
        GeminiSettings.register(workDir, session.server.url)
        session
    // gemini has no `--append-system-prompt` flag, so fold the composed
    // system prompt into the user prompt.
    val finalPrompt = SystemPromptComposer.foldIntoPrompt(
      config,
      prompt,
      extraHint = Option.when(askUser.isDefined)(AskUserMcpServer.Hint)
    )
    // `writeLine` appends a newline, which counts towards the limit.
    val promptBytes = utf8Bytes(finalPrompt).length + 1
    if promptBytes > GeminiBackend.MaxStdinBytes then
      throw OrcaFlowException(
        s"gemini prompt is $promptBytes bytes; gemini reads at most ${GeminiBackend.MaxStdinBytes} bytes of stdin and would drop the rest"
      )
    SubprocessSpawn.open("gemini", events) {
      val args = dispatch match
        case Dispatch.Resume(serverId, _) =>
          GeminiArgs.resume(serverId, config)
        case Dispatch.Fresh(_) =>
          GeminiArgs.headless(config)
      cli.spawnPiped(args, cwd = workDir)
    } { process =>
      // Without `-p`, gemini takes stdin verbatim as the prompt, on fresh and
      // `--resume` turns alike, and reads stdin as empty if nothing arrives
      // within 500 ms of starting to read (gemini-cli 0.50.0 source, probed
      // 2026-12-16).
      SubprocessSpawn.sendPrompt(process, finalPrompt)
      GeminiTurn(
        process,
        openingPrompt = mode.openingPrompt,
        outputSchema = outputSchema,
        askUser =
          askUser.fold(AskUserChannel.Unavailable)(AskUserChannel.Mcp(_))
      )
    }

private[gemini] object GeminiBackend:

  /** gemini truncates stdin past this many bytes and runs the turn on the rest
    * (gemini-cli 0.50.0 `readStdin`).
    */
  val MaxStdinBytes: Int = 8 * 1024 * 1024
