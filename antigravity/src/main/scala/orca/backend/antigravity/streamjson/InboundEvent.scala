package orca.backend.antigravity.streamjson

import orca.events.Usage
import orca.json.{JsonCodec, RawJson}

/** A step's wire `state`. */
private[antigravity] enum StepState:
  case Active, Done, Error
  case Unknown(raw: String)

private[antigravity] object StepState:
  def of(raw: String): StepState = raw match
    case "ACTIVE" => Active
    case "DONE"   => Done
    case "ERROR"  => Error
    case other    => Unknown(other)

/** A step's wire `step_type`. agy itself emits the literal `unknown` (for
  * example for a headless `ask_question`), which parses to
  * `Unknown("unknown")`.
  */
private[antigravity] enum StepType:
  case UserInput, AgentResponse, Tool, Finish, SystemMessage, ErrorMessage,
    Subagent
  case Unknown(raw: String)

private[antigravity] object StepType:
  def of(raw: String): StepType = raw match
    case "user_input"     => UserInput
    case "agent_response" => AgentResponse
    case "tool"           => Tool
    case "finish"         => Finish
    case "system_message" => SystemMessage
    case "error_message"  => ErrorMessage
    case "subagent"       => Subagent
    case other            => Unknown(other)

/** The `result` event's wire `status`. */
private[antigravity] enum ResultStatus:
  case Success, Error
  case Unknown(raw: String)

private[antigravity] object ResultStatus:
  def of(raw: String): ResultStatus = raw match
    case "SUCCESS" => Success
    case "ERROR"   => Error
    case other     => Unknown(other)

/** One line of `agy --output-format stream-json` (ADR 0027). Malformed JSON, a
  * missing `conversation_id` on `init` or `step_update`, a missing
  * `step_index`, `state` or `step_type`, and a missing `status` on `result`
  * throw `JsonReaderException`; other fields the decoder can do without are
  * optional.
  */
private[antigravity] enum InboundEvent:
  /** First line of a turn that started. `model` is present only when `--model`
    * was passed.
    */
  case Init(conversationId: String, model: Option[String])

  /** An `agent_response` step: one assistant message. `textDelta` is the next
    * chunk of its text; `usage`, on the `DONE` update, is this model request's
    * own usage.
    */
  case AgentResponse(
      step: StepRef,
      state: StepState,
      textDelta: Option[String],
      usage: Option[Usage]
  )

  /** A `tool` step. `ACTIVE` is the call; `DONE` the result, with `output`
    * absent for writes and edits; `ERROR` a failure, with the reason in
    * `error`. `parameters` is the raw JSON object.
    */
  case ToolStep(
      step: StepRef,
      state: StepState,
      toolName: Option[String],
      parameters: String,
      mcpTarget: Option[McpTarget],
      output: Option[String],
      error: Option[String]
  )

  /** A `subagent` step: one `invoke_subagent` call, naming each subagent's
    * role. The subagents' own steps are not on the wire.
    */
  case SubagentStep(step: StepRef, state: StepState, roles: List[String])

  /** Any other step, which carries nothing the decoder shows. */
  case OtherStep(step: StepRef, state: StepState, stepType: StepType)

  /** Last line of a turn. `conversationId` is `None` when agy failed before
    * opening one. `structuredOutput` is the raw JSON agy parsed against
    * `--json-schema`. `usage` is cumulative over the whole conversation, not
    * this turn.
    */
  case Result(
      conversationId: Option[String],
      status: ResultStatus,
      response: String,
      error: Option[String],
      structuredOutput: Option[String],
      deniedActions: List[DeniedAction],
      usage: Usage
  )
  case Unknown(rawEvent: String)

private[antigravity] object InboundEvent:

  private val McpToolName = "call_mcp_tool"

  def parse(line: String): InboundEvent =
    JsonCodec.readString[Envelope](line).event match
      case "init"        => parseInit(line)
      case "step_update" => parseStep(line)
      case "result"      => parseResult(line)
      case other         => Unknown(other)

  private def parseInit(line: String): InboundEvent =
    val w = JsonCodec.readString[InitEnvelope](line)
    Init(w.conversation_id, w.init.flatMap(_.model))

  private def parseStep(line: String): InboundEvent =
    val w = JsonCodec.readString[StepEnvelope](line).step_update
    val step = StepRef(w.conversation_id, w.step_index)
    val state = StepState.of(w.state)
    StepType.of(w.step_type) match
      case StepType.AgentResponse =>
        AgentResponse(step, state, w.text_delta, w.usage.map(stepUsage))
      case StepType.Tool =>
        val name = w.tool_name
        val info = w.tool_info.getOrElse(ToolInfoWire())
        ToolStep(
          step = step,
          state = state,
          toolName = name,
          parameters = info.parameters.map(_.value).getOrElse("{}"),
          mcpTarget =
            if name.contains(McpToolName) then mcpTarget(info) else None,
          output = info.output,
          error = info.error.flatMap(_.message)
        )
      case StepType.Subagent =>
        val subagents =
          w.subagent_info.map(_.subagents).getOrElse(Nil)
        SubagentStep(step, state, subagents.flatMap(_.role))
      case other => OtherStep(step, state, other)

  private def mcpTarget(info: ToolInfoWire): Option[McpTarget] =
    info.parameters.flatMap: raw =>
      val p = JsonCodec.readString[McpParametersWire](raw.value)
      for
        server <- p.ServerName
        tool <- p.ToolName
      yield McpTarget(server, tool)

  private def parseResult(line: String): InboundEvent =
    val w = JsonCodec.readString[ResultEnvelope](line).result
    Result(
      conversationId = w.conversation_id.filter(_.nonEmpty),
      status = ResultStatus.of(w.status),
      response = w.response.getOrElse(""),
      error = w.error.filter(_.nonEmpty),
      structuredOutput = w.structured_output.map(_.value),
      deniedActions = w.denied_actions.map: d =>
        DeniedAction(d.action.getOrElse(""), d.display_name.getOrElse("")),
      usage = usageOf(w.usage.getOrElse(UsageWire()), apiCalls = None)
    )

  private def stepUsage(w: UsageWire): Usage = usageOf(w, apiCalls = Some(1L))

  // `input_tokens` excludes `cache_read_tokens`, and `thinking_tokens` is part
  // of `output_tokens` (ADR 0027, finding 6), so the wire maps onto `Usage`'s
  // disjoint axes as is. agy reports no cache writes.
  private def usageOf(w: UsageWire, apiCalls: Option[Long]): Usage =
    Usage(
      freshInputTokens = w.input_tokens,
      cacheReadInputTokens = w.cache_read_tokens,
      cacheWriteInputTokens = 0L,
      outputTokens = w.output_tokens,
      reasoningOutputTokens = w.thinking_tokens,
      cost = None,
      apiCalls = apiCalls
    )

  // --- Wire shapes ---

  private case class Envelope(event: String) derives JsonCodec

  private case class InitWire(model: Option[String] = None) derives JsonCodec

  private case class InitEnvelope(
      conversation_id: String,
      init: Option[InitWire] = None
  ) derives JsonCodec

  private case class UsageWire(
      input_tokens: Long = 0L,
      output_tokens: Long = 0L,
      thinking_tokens: Long = 0L,
      cache_read_tokens: Long = 0L
  ) derives JsonCodec

  private case class ToolErrorWire(message: Option[String] = None)
      derives JsonCodec

  private case class ToolInfoWire(
      parameters: Option[RawJson] = None,
      output: Option[String] = None,
      error: Option[ToolErrorWire] = None
  ) derives JsonCodec

  private case class McpParametersWire(
      ServerName: Option[String] = None,
      ToolName: Option[String] = None
  ) derives JsonCodec

  private case class SubagentWire(role: Option[String] = None) derives JsonCodec

  private case class SubagentInfoWire(subagents: List[SubagentWire] = Nil)
      derives JsonCodec

  private case class StepWire(
      conversation_id: String,
      step_index: Int,
      state: String,
      step_type: String,
      text_delta: Option[String] = None,
      usage: Option[UsageWire] = None,
      tool_name: Option[String] = None,
      tool_info: Option[ToolInfoWire] = None,
      subagent_info: Option[SubagentInfoWire] = None
  ) derives JsonCodec

  private case class StepEnvelope(step_update: StepWire) derives JsonCodec

  private case class DeniedActionWire(
      action: Option[String] = None,
      display_name: Option[String] = None
  ) derives JsonCodec

  private case class ResultWire(
      conversation_id: Option[String] = None,
      status: String,
      response: Option[String] = None,
      error: Option[String] = None,
      structured_output: Option[RawJson] = None,
      denied_actions: List[DeniedActionWire] = Nil,
      usage: Option[UsageWire] = None
  ) derives JsonCodec

  private case class ResultEnvelope(result: ResultWire) derives JsonCodec
