package orca.backend.grok

import orca.agents.{Model, BackendTag, StructuredOutputMode}
import orca.backend.{
  LiveTurn,
  TurnRequest,
  AgentBackend,
  IdScheme,
  SessionSupport,
  SubprocessSpawn,
  SystemPromptComposer
}
import orca.effect.{FileSystem, Host}
import orca.subprocess.CliRunner
import orca.prelude.{resolvePath, given}
import ox.Ox

/** Grok Build backend, via `grok -p --output-format stream-json`. Each turn is
  * one process; it runs grok's agent host as a child that exits with it.
  */
private[orca] class GrokBackend(
    cli: CliRunner,
    /** [[GrokBackend.sessionProbe]] in production. */
    sessionExists: String -> FileSystem ?-> Boolean,
    /** Fixed at construction; every spawn runs in this directory. */
    override val workDir: os.Path
) extends AgentBackend[BackendTag.Grok.type]:

  val tag: BackendTag.Grok.type = BackendTag.Grok

  export GrokArgs.enforcementCell

  /** `--json-schema` is refused under a Cursor login (grok 2.0.21), so the
    * prompt carries the schema.
    */
  override def structuredOutputMode: StructuredOutputMode =
    StructuredOutputMode.RawText

  def cheapModel(leading: Option[Model]): Option[Model] = None

  /** [[IdScheme.ClientClaimed]]: `-s` creates the session under orca's id and
    * refuses one already in use, so the probe also answers for a claimed id
    * with nothing recorded.
    */
  val sessions: SessionSupport[BackendTag.Grok.type] =
    SessionSupport.durable(IdScheme.ClientClaimed, id => sessionExists(id))

  override protected[orca] def open(
      turn: TurnRequest[BackendTag.Grok.type]
  )(using Ox, Host): LiveTurn[BackendTag.Grok.type] =
    import turn.*
    SubprocessSpawn.open("grok", events) {
      cli.spawnPiped(
        GrokArgs.headless(
          SystemPromptComposer.foldIntoPrompt(config, prompt),
          config,
          dispatch
        ),
        cwd = workDir
      )
    } { process =>
      process.closeStdin()
      GrokTurn(process, mode.openingPrompt, outputSchema)
    }

private[orca] object GrokBackend:

  /** grok's home: `GROK_HOME`, relative to `cwd` (where grok runs), or
    * `home / ".grok"` when unset or empty.
    */
  def grokHome(
      env: String => Option[String],
      home: os.Path,
      cwd: os.Path
  ): os.Path =
    env("GROK_HOME")
      .filter(_.nonEmpty)
      .fold(home / ".grok")(resolvePath(_, cwd))

  /** Whether grok holds session `id`, under [[grokHome]]. grok's agent host
    * keeps a session in `agent-host/sessions/<id>/`, whose `meta.json` is
    * written when the session opens, before its first turn ends; other builds
    * keep it in `sessions/<encoded cwd>/<id>/`.
    */
  def sessionProbe(grokHome: os.Path): String -> FileSystem ?-> Boolean =
    id =>
      val fs = summon[FileSystem]
      val byCwd = grokHome / "sessions"
      fs.exists(grokHome / "agent-host" / "sessions" / id / "meta.json") ||
      (fs.isDir(byCwd) && fs.list(byCwd).exists(group => fs.isDir(group / id)))
