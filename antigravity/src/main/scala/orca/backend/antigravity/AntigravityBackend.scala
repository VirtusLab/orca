package orca.backend.antigravity

import orca.agents.{BackendTag, EffortSupport, Model, StructuredOutputMode}
import orca.backend.{
  AgentBackend,
  AskUserChannel,
  Dispatch,
  IdScheme,
  LiveTurn,
  SessionSupport,
  SubprocessSpawn,
  SystemPromptComposer,
  TurnRequest
}
import orca.backend.antigravity.streamjson.OutboundMessage
import orca.backend.mcp.{AskUserMcpServer, AskUserSession}
import orca.effect.Host
import orca.subprocess.CliRunner
import orca.concurrency.defaultBufferCapacity
import ox.Ox

/** Antigravity CLI backend: each turn spawns `agy` with stream-json on both
  * stdin and stdout (ADR 0027). A conversation is resumed with `--conversation
  * <id>`, the id agy reported in the previous turn's `init` event.
  *
  * An interactive `ToolSet.Full` turn stands up the `ask_user` MCP host bridge
  * ([[AskUserMcpServer]]) and registers it in the workspace's
  * `.agents/mcp_config.json` ([[AntigravityMcpConfig]]). Interactive turns on
  * the other tool sets cannot ask questions: their `mcp(*)` deny rule blocks
  * every MCP call, an allow rule does not override it, and agy's rule patterns
  * cannot exclude one server (agy 1.5.32, ADR 0027).
  */
private[orca] class AntigravityBackend(
    cli: CliRunner,
    /** Fixed at construction; every spawn runs in this directory. */
    override val workDir: os.Path
) extends AgentBackend[BackendTag.Antigravity.type]:

  val tag: BackendTag.Antigravity.type = BackendTag.Antigravity

  export AntigravityArgs.enforcementCell

  /** `--json-schema` validates the final reply, and the decoder reads the
    * parsed value; no tool carries it.
    */
  override def structuredOutputMode: StructuredOutputMode =
    StructuredOutputMode.RawText

  def cheapModel(leading: Option[Model]): Option[Model] =
    Some(AntigravityModels.Cheap)

  /** agy mints the conversation id and keeps conversations in one store for
    * every directory, so a recorded id is resumable when the store lists it. A
    * non-zero exit of the listing reads as absent.
    */
  val sessions: SessionSupport[BackendTag.Antigravity.type] =
    SessionSupport.durable(
      IdScheme.ServerMinted,
      id =>
        val result = cli.run(AntigravityConversations.listArgv, cwd = workDir)
        result.exitCode == 0 &&
        AntigravityConversations.contains(result.stdout, id)
    )

  /** Spawns `agy`, writes the prompt (with the system prompt folded in, as agy
    * has no flag for one) to stdin, and closes it: agy stays alive until stdin
    * closes.
    */
  override protected[orca] def open(
      turn: TurnRequest[BackendTag.Antigravity.type]
  )(using Ox, Host): LiveTurn[BackendTag.Antigravity.type] =
    import turn.*
    val askUser: Option[AskUserSession] =
      Option.when(
        mode.isInteractive && AntigravityArgs.runsMcp(
          config.tools,
          config.autoApprove
        )
      ):
        val session = AskUserSession.allocate()
        AntigravityMcpConfig.register(workDir, session.server.url)
        session
    val effort = config.effort.map(EffortSupport.antigravity.wire)
    SubprocessSpawn.open("agy", events) {
      val args = dispatch match
        case Dispatch.Resume(wireId, _) =>
          AntigravityArgs.resume(wireId, config, effort, outputSchema)
        case Dispatch.Fresh(_) =>
          AntigravityArgs.headless(config, effort, outputSchema)
      cli.spawnPiped(args, cwd = workDir)
    } { process =>
      process.writeLine(
        OutboundMessage.user(
          SystemPromptComposer.foldIntoPrompt(
            config,
            prompt,
            extraHint = Option.when(askUser.isDefined)(AskUserMcpServer.Hint)
          )
        )
      )
      process.closeStdin()
      AntigravityTurn(
        process,
        configuredModel = config.model,
        openingPrompt = mode.openingPrompt,
        outputSchema = outputSchema,
        askUser =
          askUser.fold(AskUserChannel.Unavailable)(AskUserChannel.Mcp(_))
      )
    }
