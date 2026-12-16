package orca.backend.cursor

import orca.agents.{Model, BackendTag, StructuredOutputMode}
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
import orca.effect.{FileSystem, Host, Processes}
import orca.subprocess.CliRunner
import ox.Ox

/** Cursor backend via `cursor-agent -p --output-format stream-json`. */
private[orca] class CursorBackend(
    cli: CliRunner,
    /** [[CursorBackend.historyProbe]] in production. */
    historyExists: (os.Path, String) -> (FileSystem, Processes) ?-> Boolean,
    /** Fixed at construction; every spawn runs in this directory. */
    override val workDir: os.Path
) extends AgentBackend[BackendTag.Cursor.type]:

  val tag: BackendTag.Cursor.type = BackendTag.Cursor

  export CursorArgs.enforcementCell

  override def structuredOutputMode: StructuredOutputMode =
    StructuredOutputMode.RawText

  def cheapModel(leading: Option[Model]): Option[Model] =
    leading.orElse(Some(CursorModels.Composer))

  val sessions: SessionSupport[BackendTag.Cursor.type] =
    SessionSupport.durable(
      IdScheme.ServerMinted,
      id => historyExists(workDir, id)
    )

  override protected[orca] def open(
      turn: TurnRequest[BackendTag.Cursor.type]
  )(using Ox, Host): LiveTurn[BackendTag.Cursor.type] =
    import turn.*
    val finalPrompt = SystemPromptComposer.foldIntoPrompt(config, prompt)
    SubprocessSpawn.open("cursor-agent", events) {
      val args = dispatch match
        case Dispatch.Resume(serverId, _) =>
          CursorArgs.resume(serverId, finalPrompt, config)
        case Dispatch.Fresh(_) => CursorArgs.headless(finalPrompt, config)
      cli.spawnPiped(args, cwd = workDir)
    } { process =>
      process.closeStdin()
      CursorTurn(
        process,
        workDir = workDir,
        openingPrompt = mode.openingPrompt,
        outputSchema = outputSchema,
        askUser = AskUserChannel.Unavailable
      )
    }

private[orca] object CursorBackend:

  /** Cursor's sessions are durable: a wire id resumes when its store for the
    * checkout under `chatsRoot` verifies through
    * [[CursorSessionStore.resumable]].
    */
  def historyProbe(
      cli: CliRunner,
      chatsRoot: os.Path
  ): (os.Path, String) -> (FileSystem, Processes) ?-> Boolean =
    (workDir, id) =>
      CursorSessionStore
        .checkoutChats(workDir, chatsRoot)
        .flatMap(CursorSessionStore.database(_, id))
        .exists(CursorSessionStore.resumable(_, workDir, cli))
