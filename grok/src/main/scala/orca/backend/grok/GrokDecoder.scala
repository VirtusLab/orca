package orca.backend.grok

import orca.agents.{BackendTag, Model, WireSessionId}
import orca.events.{TurnDebit, Usage}
import orca.backend.{
  AgentResult,
  AskUserChannel,
  LiveTurn,
  TurnEvent,
  DecodedTurnSpec,
  LineDecoder,
  Settled,
  Step,
  DecodedTurn,
  StreamSource
}
import orca.subprocess.PipedCliProcess
import orca.backend.grok.jsonl.InboundEvent
import orca.effect.Host
import ox.Ox

/** Decodes a `grok -p --output-format stream-json` turn. grok writes each
  * assistant message whole, and a model call's tool calls after its text, so a
  * message ends at a tool result or at the settle.
  *
  * A turn that fails, or ends on a refused tool call, writes no `result` line;
  * [[DecodedTurn]] reports that from the exit code and stderr.
  */
private[grok] object GrokDecoder
    extends LineDecoder[BackendTag.Grok.type, GrokDecoder.State]:

  final case class State(
      sessionId: Option[WireSessionId[BackendTag.Grok.type]],
      model: Option[Model],
      reply: Reply
  )

  /** The turn's reply so far. It is the latest assistant message rather than
    * `result`'s text, which joins every message with nothing between them.
    */
  enum Reply:
    /** No assistant message yet: `result`'s text stands in. */
    case NoMessage
    case Latest(text: String)

    /** A tool call followed the latest message, so it is narration; a final
      * model call that writes no text leaves the reply empty.
      */
    case Superseded

  private type Out = Step[BackendTag.Grok.type, State]

  def backendName: String = "grok"

  def terminalMessageNoun: String = "a result event"

  def init: State = State(None, None, Reply.NoMessage)

  def line(state: State, line: String)(using Host): Out =
    InboundEvent.parse(line) match
      case InboundEvent.Init(sessionId, model) =>
        Step.continue(
          state.copy(
            sessionId = Some(WireSessionId(sessionId)),
            model = model.map(Model.apply)
          )
        )
      case InboundEvent.ThinkingDelta(text) =>
        Step.continue(state, TurnEvent.AssistantThinkingDelta(text))
      case InboundEvent.AssistantText(text) =>
        Step.continue(
          state.copy(reply = Reply.Latest(text)),
          TurnEvent.AssistantTextDelta(text)
        )
      case InboundEvent.ToolStarted(name, payload) =>
        val reply = state.reply match
          case Reply.Latest(_) => Reply.Superseded
          case other           => other
        Step.continue(
          state.copy(reply = reply),
          TurnEvent.AssistantToolCall(name, payload)
        )
      case InboundEvent.ToolCompleted(name, ok, payload) =>
        Step.continue(
          state,
          TurnEvent.ToolResult(Some(name), ok, payload),
          TurnEvent.AssistantMessageEnd
        )
      case InboundEvent.Result(text, usage, success) =>
        Step.Settle(state, Nil, settle(state, text, usage, success))
      case InboundEvent.Ignored(_) => Step.continue(state)

  def failedTurnDebit(state: State): TurnDebit = TurnDebit.Unobserved

  private def settle(
      state: State,
      resultText: Option[String],
      usage: Option[Usage],
      success: Boolean
  ): Settled[BackendTag.Grok.type] =
    val debit = usage.fold[TurnDebit](TurnDebit.Unobserved)(
      TurnDebit.Observed(_, state.model)
    )
    (success, state.sessionId) match
      case (true, Some(sessionId)) =>
        Settled.Succeeded(
          AgentResult(
            sessionId,
            output(state.reply, resultText),
            usage.getOrElse(Usage.empty),
            state.model
          )
        )
      case (true, None) =>
        Settled.Failed(
          "grok finished without an init event's session id",
          debit
        )
      case (false, _) =>
        Settled.Failed(
          s"grok's turn ended unsuccessfully${resultText.filter(_.nonEmpty).fold("")(t => s": $t")}",
          debit
        )

  private def output(reply: Reply, resultText: Option[String]): String =
    reply match
      case Reply.NoMessage    => resultText.getOrElse("")
      case Reply.Latest(text) => text
      case Reply.Superseded   => ""

private[grok] object GrokTurn:

  def apply(
      process: PipedCliProcess,
      openingPrompt: Option[String],
      outputSchema: Option[String]
  )(using Ox, Host): LiveTurn[BackendTag.Grok.type] =
    DecodedTurn.start(
      StreamSource.fromProcess(process),
      DecodedTurnSpec(
        openingPrompt = openingPrompt,
        outputSchema = outputSchema,
        askUser = AskUserChannel.Unavailable
      ),
      GrokDecoder
    )
