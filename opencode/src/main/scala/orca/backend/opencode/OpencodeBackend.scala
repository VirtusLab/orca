package orca.backend.opencode

import orca.json.JsonCodec
import orca.effect.{Clock, Host, Network, Processes, Random}
import orca.backend.{
  AskUserChannel,
  LiveTurn,
  TurnRequest,
  Dispatch,
  AgentBackend,
  TurnMode,
  SystemPromptComposer,
  IdScheme,
  SessionSupport,
  StreamSource
}
import orca.agents.{
  Model,
  AutoApprove,
  BackendTag,
  AgentConfig,
  EnforcementCell,
  StructuredOutputMode,
  ToolSet,
  TurnDispatch,
  WireSessionId
}
import orca.events.OrcaListener
import orca.subprocess.CliRunner
import orca.backend.opencode.OpencodeApi.{
  DefaultModel,
  PromptBody,
  SessionCreateBody,
  SessionCreated,
  SessionPermissionsBody,
  SwitchModelBody
}
import ox.Ox

import orca.prelude.NonFatal

/** Seam between the backend and the shared `opencode serve` owner — lets tests
  * substitute a fake without a real process. `http` may spawn on first call.
  */
private[opencode] trait OpencodeServerHandle:
  def http(): OpencodeHttp

/** OpenCode backend (ADR 0014). Drives a shared opencode 2.x `opencode serve`
  * over HTTP+SSE.
  *
  * Each turn sets the session's permission rules and model, opens its own `GET
  * /api/event` SSE stream, sends the prompt, and reads the result off the
  * stream via [[OpencodeTurn]]. The single [[OpencodeServerHandle]] is built
  * once at construction and shared across turns; the process spawn behind it
  * stays lazy.
  *
  * A turn relies on the server emitting a terminal `session.execution.*` (or
  * closing the SSE stream). There is no per-turn timeout at this layer, nor at
  * any other — a server that wedges mid-turn wedges the flow until the run is
  * cancelled.
  */
private[orca] object OpencodeBackend:
  /** Build the backend with its server fixed at construction. orca flows run in
    * one repo, so the server's `workDir` is pinned here — the same value
    * [[AgentBackend.workDir]] exposes.
    */
  def apply(
      cli: CliRunner,
      workDir: os.Path,
      events: OrcaListener,
      launcher: OpencodeLauncher = OpencodeLauncher.default
  )(using Ox, Clock, Network, Processes, Random): OpencodeBackend =
    new OpencodeBackend(
      OpencodeServer(
        cli,
        workDir,
        events,
        launcher,
        (url, password) => NetworkOpencodeHttp.start(url, password)
      ),
      workDir
    )

/** `server` and `workDir` must agree; `apply` is the only production
  * constructor.
  */
private[orca] class OpencodeBackend(
    server: OpencodeServerHandle,
    override val workDir: os.Path
) extends AgentBackend[BackendTag.Opencode.type]:

  /** Probe `http` for the given session id via `GET /api/session/<id>` → status
    * 200; `false` on any transport error. The [[orca.agents.SessionId.isSafe]]
    * guard must have passed before this is called — it is not re-checked here.
    */
  private[opencode] def probeSession(id: String, http: OpencodeHttp)(using
      Network
  ): Boolean =
    try http.getStatus(s"/api/session/$id") == 200
    catch case NonFatal(_) => false

  val tag: BackendTag.Opencode.type = BackendTag.Opencode

  export OpencodeArgs.enforcementCell

  /** opencode 2.x's prompt has no output-format field. */
  override def structuredOutputMode: StructuredOutputMode =
    StructuredOutputMode.RawText

  // Provider-matched so incidental work doesn't pull in a second provider's
  // auth: an openai-led agent's cheap is an openai model, a claude-agent-led
  // one's is claude-agent haiku, otherwise anthropic haiku. Reads the
  // provider prefix directly (not OpencodeModel.split, which
  // throws on a bare id) so resolving cheap can never break a flow.
  def cheapModel(leading: Option[Model]): Option[Model] =
    leading.map(m => Model.name(m).takeWhile(_ != '/')) match
      case Some("openai")       => Some(OpencodeModels.OpenaiLuna)
      case Some("claude-agent") => Some(OpencodeModels.ClaudeAgentHaiku)
      case _                    => Some(OpencodeModels.AnthropicHaiku)

  /** The sole session handle. [[IdScheme.ServerMinted]]: the caller's stable id
    * maps to opencode's server-minted `ses_…` id, so subsequent turns resume
    * it.
    */
  val sessions: SessionSupport[BackendTag.Opencode.type] =
    SessionSupport.durable(
      IdScheme.ServerMinted,
      // No `server.started &&` guard: opencode persists sessions in a global
      // on-disk DB that a freshly (lazily) spawned server resumes, so the probe
      // must be allowed to force the spawn. Safe because
      // `SessionSupport` probes a server-minted id only when one is mapped, so
      // the forced spawn only fires on a genuine resume — when the server is
      // about to be needed anyway.
      id => probeSession(id, server.http())
    )

  /** The server `ses_…` to drive: a fresh `POST /api/session`, or the one
    * `dispatch` resumes.
    */
  private def serverSessionFor(
      http: OpencodeHttp,
      dispatch: Dispatch[BackendTag.Opencode.type]
  )(using Network): String =
    dispatch match
      case Dispatch.Resume(serverId, _) => WireSessionId.value(serverId)
      case Dispatch.Fresh(_)            =>
        val resp = http.postJson(
          "/api/session",
          JsonCodec.writeString(SessionCreateBody())
        )
        JsonCodec.readString[SessionCreated](resp).data.id

  /** Sets what this turn's config asks of the session: the permission rules
    * always (they replace the previous turn's), the model when one applies.
    */
  private def configureSession(
      http: OpencodeHttp,
      serverSession: String,
      config: AgentConfig,
      mode: TurnMode
  )(using Network): Unit =
    val _ = http.patchJson(
      s"/api/session/$serverSession",
      JsonCodec.writeString(
        SessionPermissionsBody(OpencodeArgs.permissions(config, mode))
      )
    )
    // Set on every turn, so a model or effort an earlier turn set on the
    // session doesn't carry over. With no model at all the prompt fails on
    // the server, which reports why.
    config.model
      .orElse(defaultModel(http))
      .foreach: model =>
        val _ = http.postJson(
          s"/api/session/$serverSession/model",
          JsonCodec.writeString(
            SwitchModelBody(OpencodeArgs.modelRef(model, config.effort))
          )
        )

  private def defaultModel(http: OpencodeHttp)(using Network): Option[Model] =
    JsonCodec
      .readString[DefaultModel](http.get("/api/model/default"))
      .data
      .map(_.toModel)

  /** Resolve and configure the server session, THEN open the SSE stream: both
    * can throw (a failed POST/PATCH, or a bad resume id), and opening the
    * stream first would leak the `GET /api/event` connection on that failure.
    * The `try`/`catch` is defense-in-depth for any throw between the stream
    * opening and [[openTurn]] handing it to the owning [[OpencodeTurn]] (whose
    * own `catch` only covers the later prompt POST). The turn owns its stream:
    * it interrupts on the terminal event or `cancel`. The stream closes at the
    * end of the turn's scope at the latest.
    */
  override protected[orca] def open(
      turn: TurnRequest[BackendTag.Opencode.type]
  )(using Ox, Host): LiveTurn[BackendTag.Opencode.type] =
    import turn.*
    val http = server.http()
    val serverSession = serverSessionFor(http, dispatch)
    configureSession(http, serverSession, config, mode)
    val source = http.events()
    try
      openTurn(
        http,
        source,
        serverSession,
        config,
        prompt,
        outputSchema,
        mode
      )
    catch
      case e =>
        source.interrupt()
        throw e

  /** Start the reader on the SSE stream **then** send the prompt, so no turn
    * events are missed. [[open]] resolves the server session and opens `source`
    * in the leak-safe order.
    */
  private def openTurn(
      http: OpencodeHttp,
      source: StreamSource,
      serverSession: String,
      config: AgentConfig,
      prompt: String,
      outputSchema: Option[String],
      mode: TurnMode
  )(using Ox, Host): LiveTurn[BackendTag.Opencode.type] =
    val live = OpencodeTurn(
      source,
      http,
      serverSession,
      outputSchema,
      askUser =
        if mode.isInteractive then AskUserChannel.Native
        else AskUserChannel.Unavailable,
      openingPrompt = mode.openingPrompt
    )
    val body = PromptBody(SystemPromptComposer.foldIntoPrompt(config, prompt))
    try
      val _ = http.postJson(
        s"/api/session/$serverSession/prompt",
        JsonCodec.writeString(body)
      )
    catch
      // The reader is already live on the SSE stream; cancel it so it doesn't
      // sit blocked until scope teardown if the turn never started.
      case e =>
        live.cancel()
        throw e
    live
