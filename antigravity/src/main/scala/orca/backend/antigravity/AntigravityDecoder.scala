package orca.backend.antigravity

import orca.agents.{BackendTag, Model, WireSessionId}
import orca.events.{TurnDebit, Usage}
import orca.backend.{
  AgentResult,
  AskUserChannel,
  DecodedTurn,
  DecodedTurnSpec,
  LineDecoder,
  LiveTurn,
  Settled,
  Step,
  StreamSource,
  TurnEvent
}
import orca.backend.antigravity.streamjson.{
  DeniedAction,
  InboundEvent,
  McpTarget,
  ResultStatus,
  StepRef,
  StepState
}
import orca.backend.mcp.AskUserMcpServer
import orca.effect.Host
import orca.subprocess.PipedCliProcess
import ox.Ox

/** Decodes an `agy --output-format stream-json` turn into `TurnEvent`s (ADR
  * 0027).
  *
  * A message is one model request: an `agent_response` step's text plus the
  * tool calls it made, which agy reports after that step. Turn usage is the sum
  * of the step usages, since `result.usage` covers the whole conversation.
  * Every update of an `ask_user` MCP step is dropped: the bridge already
  * surfaced the question, and each update names the server and tool, so no call
  * has to be remembered.
  *
  * @param configuredModel
  *   the `--model` the turn was spawned with, reported when `init` names none
  */
private[antigravity] final class AntigravityDecoder(
    configuredModel: Option[Model]
) extends LineDecoder[BackendTag.Antigravity.type, AntigravityDecoder.State]:
  import AntigravityDecoder.State

  private type Out = Step[BackendTag.Antigravity.type, State]

  def backendName: String = "agy"

  def terminalMessageNoun: String = "a result event"

  def init: State =
    State(
      wireId = None,
      model = configuredModel,
      usage = Usage.empty,
      response = None,
      toolNames = Map.empty
    )

  def line(state: State, line: String)(using Host): Out =
    InboundEvent.parse(line) match
      case InboundEvent.Init(conversationId, model) =>
        Step.continue(
          state.copy(
            wireId = Some(WireSessionId(conversationId)),
            model = model.map(Model.apply).orElse(state.model)
          )
        )
      case InboundEvent.AgentResponse(step, textDelta, usage) =>
        agentResponse(state, step, textDelta, usage)
      case t: InboundEvent.ToolStep if t.mcpTarget.contains(AskUser) =>
        Step.continue(state)
      case t: InboundEvent.ToolStep =>
        tool(
          state,
          t.step,
          t.state,
          name = displayName(t.toolName, t.mcpTarget),
          input = t.parameters,
          output = t.output,
          error = t.error
        )
      case InboundEvent.SubagentStep(step, stepState, roles) =>
        val input = roles.mkString(", ")
        tool(
          state,
          step,
          stepState,
          name = SubagentTool,
          input = input,
          // agy streams no subagent output, so the result repeats the roles.
          output = Some(input),
          error = None
        )
      case InboundEvent.OtherStep      => Step.continue(state)
      case result: InboundEvent.Result => settle(state, result)
      case InboundEvent.Unknown(_)     => Step.continue(state)

  /** The step usages seen so far; agy reports usage per model request. */
  def failedTurnDebit(state: State): TurnDebit =
    TurnDebit.Observed(state.usage, state.model)

  /** Lines agy prints next to a stream that already says the same: a headless
    * denial (the `result` names the actions), a print timeout's preamble and
    * the `--mode auto` fallback warning (agy 1.5.32). `error:` and `AGY_ERROR:`
    * lines are kept, since a turn failing before `init` has no other text.
    */
  override def isStderrNoise(line: String): Boolean =
    line.startsWith("jetski:") ||
      line.startsWith("[agy] print timeout") ||
      line.startsWith("--mode auto is not available")

  private def agentResponse(
      state: State,
      step: StepRef,
      textDelta: Option[String],
      usage: Option[Usage]
  ): Out =
    val boundary =
      if state.response.contains(step) then Nil
      else List(TurnEvent.AssistantMessageEnd)
    val text = textDelta.filter(_.nonEmpty).map(TurnEvent.AssistantTextDelta(_))
    Step.Continue(
      state.copy(
        response = Some(step),
        usage = usage.fold(state.usage)(state.usage + _)
      ),
      boundary ++ text
    )

  private def tool(
      state: State,
      step: StepRef,
      stepState: StepState,
      name: String,
      input: String,
      output: Option[String],
      error: Option[String]
  ): Out =
    val known = state.toolNames.getOrElse(step, name)
    def result(ok: Boolean, content: String): Out =
      Step.continue(
        state.copy(toolNames = state.toolNames - step),
        TurnEvent.ToolResult(Some(known), ok, content)
      )
    stepState match
      case StepState.Active =>
        Step.continue(
          state.copy(toolNames = state.toolNames + (step -> name)),
          TurnEvent.AssistantToolCall(name, input)
        )
      case StepState.Done       => result(ok = true, output.getOrElse(""))
      case StepState.Error      => result(ok = false, error.getOrElse(""))
      case StepState.Unknown(_) => Step.continue(state)

  private def settle(state: State, result: InboundEvent.Result): Out =
    val debit = TurnDebit.Observed(state.usage, state.model)
    val wireId =
      state.wireId.orElse(result.conversationId.map(WireSessionId(_)))
    val settled = (result.status, wireId) match
      case (ResultStatus.Success, _) if result.deniedActions.nonEmpty =>
        Settled.Failed(denied(result.deniedActions, wireId), debit)
      case (ResultStatus.Success, Some(id)) =>
        Settled.Succeeded(
          AgentResult(
            id,
            // agy's `response` holds all the turn's prose, so a structured
            // reply is read from the field agy parsed against the schema.
            result.structuredOutput.getOrElse(result.response),
            state.usage,
            state.model
          )
        )
      case (ResultStatus.Success, None) =>
        Settled.Failed(
          "agy completed the turn without a conversation id to resume",
          debit
        )
      case (ResultStatus.Error, _) =>
        Settled.Failed(
          s"agy turn failed: ${result.error.getOrElse("no error given")}",
          debit
        )
      case (ResultStatus.Unknown(raw), _) =>
        Settled.Failed(s"agy turn ended with status '$raw'", debit)
    Step.Settle(state, Nil, settled)

  private def denied(
      actions: List[DeniedAction],
      wireId: Option[WireSessionId[BackendTag.Antigravity.type]]
  ): String =
    val names = actions
      .map: a =>
        (a.action, a.displayName) match
          case (Some(action), Some(name)) => s"$action ($name)"
          case (Some(action), None)       => action
          case (None, Some(name))         => name
          case (None, None)               => "an unnamed action"
      .mkString(", ")
    val resume = wireId.fold("agy")(id => s"agy --conversation ${id.value}")
    s"agy stopped the turn: headless mode denied $names. To approve it, " +
      s"continue the conversation interactively with `$resume`."

  private def displayName(
      toolName: Option[String],
      mcp: Option[McpTarget]
  ): String =
    mcp.fold(toolName.getOrElse(UnnamedTool))(t => s"${t.server}/${t.tool}")

  /** The `ask_user` tool as agy names an MCP call to it. */
  private val AskUser =
    McpTarget(
      server = AskUserMcpServer.ServerName,
      tool = AskUserMcpServer.ToolSlug
    )

  private val SubagentTool = "invoke_subagent"
  private val UnnamedTool = "tool"

private[antigravity] object AntigravityDecoder:

  /** @param response
    *   the `agent_response` step the open message belongs to
    * @param toolNames
    *   the display name each open tool step announced
    */
  final case class State(
      wireId: Option[WireSessionId[BackendTag.Antigravity.type]],
      model: Option[Model],
      usage: Usage,
      response: Option[StepRef],
      toolNames: Map[StepRef, String]
  )

private[antigravity] object AntigravityTurn:

  /** Starts decoding `process` into the caller's turn scope. */
  def apply(
      process: PipedCliProcess,
      configuredModel: Option[Model],
      openingPrompt: Option[String],
      outputSchema: Option[String],
      askUser: AskUserChannel
  )(using Ox, Host): LiveTurn[BackendTag.Antigravity.type] =
    DecodedTurn.start(
      StreamSource.fromProcess(process),
      DecodedTurnSpec(
        openingPrompt = openingPrompt,
        outputSchema = outputSchema,
        askUser = askUser
      ),
      AntigravityDecoder(configuredModel)
    )
