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
import orca.effect.Host
import orca.subprocess.CliRunner
import ox.Ox

/** Antigravity CLI backend: each turn spawns `agy` with stream-json on both
  * stdin and stdout (ADR 0027). A conversation is resumed with `--conversation
  * <id>`, the id agy reported in the previous turn's `init` event.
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
          SystemPromptComposer.foldIntoPrompt(config, prompt)
        )
      )
      process.closeStdin()
      AntigravityTurn(
        process,
        configuredModel = config.model,
        openingPrompt = mode.openingPrompt,
        outputSchema = outputSchema,
        askUser = AskUserChannel.Unavailable
      )
    }
