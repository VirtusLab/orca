package orca.backend.opencode

import orca.json.JsonCodec
import orca.backend.{
  AgentResult,
  ApprovalDecision,
  AskUserChannel,
  ChannelEvent,
  LiveTurn,
  TurnEvent,
  DecodedTurnSpec,
  LineDecoder,
  Settled,
  Step,
  DecodedTurn,
  StreamSource
}
import orca.events.{TurnDebit, Usage}
import orca.agents.{BackendTag, Model, WireSessionId}
import orca.backend.opencode.OpencodeApi.{
  FormReplyBody,
  PermissionDecision,
  PermissionReplyBody,
  SessionPermissionsBody
}
import orca.backend.opencode.OpencodeEvent.StepUsage

import orca.effect.{Host, Network}
import ox.Ox

import orca.prelude.NonFatal

/** Decodes one OpenCode turn off its `GET /api/event` SSE stream (ADR 0014):
  * SSE frame → [[OpencodeEvent]] → `TurnEvent`. One step (model call) is one
  * assistant message; the turn ends at `session.execution.*`. The SSE stream
  * stays open after a turn; the settle closes it.
  *
  * `session` is the server-allocated `ses_…` this turn runs in; the firehose
  * carries other sessions, so every event is filtered to it. Replies to
  * questions and permission requests go back over HTTP via [[http]].
  */
private[opencode] final class OpencodeDecoder(
    http: OpencodeHttp,
    session: String
) extends LineDecoder[BackendTag.Opencode.type, OpencodeDecoder.State]:

  import OpencodeDecoder.State

  private type Out = Step[BackendTag.Opencode.type, State]

  def backendName: String = "opencode"

  def terminalMessageNoun: String = "a session.execution event"

  def init: State = State(
    messageText = "",
    lastText = None,
    toolNames = Map.empty,
    steps = Nil,
    model = None
  )

  /** Best-effort interrupt, so a turn that ended unsettled — cancelled, or its
    * stream lost — stops running (and writing) on the shared server. A settled,
    * idle session may be resumed next turn, so it is left alone.
    */
  override def onUnsettledEnd()(using Host): Unit =
    try
      val _ = http.postJson(
        s"/api/session/$session/interrupt?resume=false",
        "{}"
      )
    catch case NonFatal(_) => ()

  /** Best-effort: clears the permission rules this turn set on the session, so
    * they don't restrict whoever drives the session next (e.g. `orca continue`
    * in the opencode TUI). A crash skips this; the resume path clears them too.
    */
  override def onEnd()(using Host): Unit =
    try
      val _ = http.patchJson(
        s"/api/session/$session",
        JsonCodec.writeString(SessionPermissionsBody(Nil))
      )
    catch case NonFatal(_) => ()

  def line(state: State, rawLine: String)(using Host): Out =
    sseData(rawLine)
      .map(OpencodeEvent.parse)
      // Drop other sessions' frames, including subagents' child sessions.
      .filter(_.sessionId.contains(session))
      .fold(Step.continue(state))(translate(state, _))

  /** The JSON payload of one SSE line, or `None` for blank / comment / framing
    * lines (`event:`, `id:`, heartbeat `:`).
    */
  private def sseData(line: String): Option[String] =
    if line.startsWith("data:") then
      val payload = line.stripPrefix("data:").trim
      Option.when(payload.nonEmpty)(payload)
    else None

  private def translate(state: State, event: OpencodeEvent): Out = event match
    case OpencodeEvent.TextDelta(_, delta) =>
      Step.continue(
        state.copy(messageText = state.messageText + delta),
        TurnEvent.AssistantTextDelta(delta)
      )
    case OpencodeEvent.ReasoningDelta(_, delta) =>
      Step.continue(state, TurnEvent.AssistantThinkingDelta(delta))
    case OpencodeEvent.ToolNamed(_, callId, tool) =>
      Step.continue(state.copy(toolNames = state.toolNames + (callId -> tool)))
    case OpencodeEvent.ToolCalled(_, callId, input) =>
      Step.continue(
        state,
        TurnEvent.AssistantToolCall(toolName(state, callId), input)
      )
    case OpencodeEvent.ToolFinished(_, callId, ok, output) =>
      Step.continue(
        state,
        TurnEvent.ToolResult(Some(toolName(state, callId)), ok, output)
      )
    case OpencodeEvent.StepStarted(_, model) =>
      Step.continue(state.copy(model = model.orElse(state.model)))
    case OpencodeEvent.StepEnded(_, usage) =>
      Step.continue(
        state.copy(
          messageText = "",
          lastText = state.latestText,
          steps = usage :: state.steps
        ),
        TurnEvent.AssistantMessageEnd
      )
    case OpencodeEvent.PermissionAsked(_, id, action, resources) =>
      Step.continue(
        state,
        TurnEvent.Approval(
          ChannelEvent.ApproveTool(
            action,
            resources.mkString(" "),
            decision => replyToPermission(id)(decision)
          )
        )
      )
    case OpencodeEvent.QuestionAsked(_, formId, fieldKey, question) =>
      Step.continue(
        state,
        TurnEvent.Question(
          ChannelEvent.UserQuestion(
            question,
            answer => replyToQuestion(formId, fieldKey)(answer)
          )
        )
      )
    case OpencodeEvent.Succeeded(_)       => finishTurn(state)
    case OpencodeEvent.Failed(_, message) => failTurn(state, message)
    case OpencodeEvent.Ignored            => Step.continue(state)

  /** A call announced without a name (protocol drift) renders as `tool`. */
  private def toolName(state: State, callId: String): String =
    state.toolNames.getOrElse(callId, "tool")

  /** A turn that succeeded without any step is a failure; otherwise settle with
    * the last message's text.
    */
  private def finishTurn(state: State): Out =
    if state.steps.isEmpty && state.messageText.isEmpty then
      failTurn(state, "session finished without an assistant message")
    else
      Step.Settle(
        state,
        Nil,
        Settled.Succeeded(
          AgentResult[BackendTag.Opencode.type](
            WireSessionId(session),
            state.latestText.getOrElse(""),
            usageOf(state.steps).getOrElse(Usage.empty),
            state.model
          )
        )
      )

  private def failTurn(state: State, message: String): Out =
    Step.Settle(state, Nil, Settled.Failed(message, failedTurnDebit(state)))

  /** A turn that fails part-way still owes what its finished steps spent; one
    * that finished no step measured nothing.
    */
  def failedTurnDebit(state: State): TurnDebit =
    usageOf(state.steps).fold(TurnDebit.Unobserved): usage =>
      TurnDebit.Observed(usage, state.model)

  private def usageOf(steps: List[StepUsage]): Option[Usage] =
    Option.when(steps.nonEmpty):
      val costs = steps.flatMap(_.cost)
      Usage(
        freshInputTokens = steps.map(_.tokens.input).sum,
        cacheReadInputTokens = steps.map(_.tokens.cache.read).sum,
        cacheWriteInputTokens = steps.map(_.tokens.cache.write).sum,
        outputTokens = steps.map(_.tokens.output).sum,
        reasoningOutputTokens = steps.map(_.tokens.reasoning).sum,
        cost = Option.when(costs.nonEmpty)(costs.sum),
        apiCalls = None
      )

  private def replyToQuestion(formId: String, fieldKey: String)(
      answer: String
  )(using Network): Unit =
    val _ = http.postJson(
      s"/api/session/$session/form/$formId/reply",
      JsonCodec.writeString(FormReplyBody(Map(fieldKey -> answer)))
    )

  private def replyToPermission(
      requestId: String
  )(decision: ApprovalDecision)(using Network): Unit =
    val verdict = decision match
      case ApprovalDecision.Allow => PermissionDecision.Once
      case ApprovalDecision.Deny  => PermissionDecision.Reject
    val _ = http.postJson(
      s"/api/session/$session/permission/$requestId/reply",
      JsonCodec.writeString(PermissionReplyBody(verdict))
    )

private[opencode] object OpencodeDecoder:

  /** `messageText` accrues the current step's text; `lastText` is the text of
    * the last finished step that had any. `steps` holds each finished step's
    * usage, newest first.
    */
  final case class State(
      messageText: String,
      lastText: Option[String],
      toolNames: Map[String, String],
      steps: List[StepUsage],
      model: Option[Model]
  ):
    /** The current step's text if it has any, else the last finished step's. */
    def latestText: Option[String] =
      Option.when(messageText.nonEmpty)(messageText).orElse(lastText)

private[opencode] object OpencodeTurn:

  /** Starts decoding `source` into the caller's turn scope. */
  def apply(
      source: StreamSource,
      http: OpencodeHttp,
      session: String,
      outputSchema: Option[String],
      askUser: AskUserChannel,
      openingPrompt: Option[String] = None
  )(using Ox, Host): LiveTurn[BackendTag.Opencode.type] =
    DecodedTurn.start(
      source,
      DecodedTurnSpec(
        openingPrompt = openingPrompt,
        outputSchema = outputSchema,
        askUser = askUser
      ),
      OpencodeDecoder(http, session)
    )
