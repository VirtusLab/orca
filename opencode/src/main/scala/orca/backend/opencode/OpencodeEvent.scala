package orca.backend.opencode

import orca.json.JsonCodec
import orca.json.RawJson
import orca.agents.Model
import orca.backend.opencode.OpencodeApi.ModelRead

/** One event parsed from the OpenCode 2.x `GET /api/event` SSE stream (ADR
  * 0014).
  *
  * Each SSE frame is `{id, type, data}`. Only the events the decoder acts on
  * get a variant; everything else (`server.*`, `session.status`,
  * `session.usage.*`, …) collapses to [[Ignored]]. [[sessionId]] lifts the
  * owning session so the decoder can keep only its own turn's events.
  */
private[opencode] enum OpencodeEvent:
  case TextDelta(session: String, delta: String)
  case ReasoningDelta(session: String, delta: String)

  /** A tool call's name is known; its input arrives with [[ToolCalled]] under
    * the same `callId`.
    */
  case ToolNamed(session: String, callId: String, tool: String)

  /** A tool call's full input (JSON), sent once per call. */
  case ToolCalled(session: String, callId: String, input: String)

  case ToolFinished(
      session: String,
      callId: String,
      ok: Boolean,
      output: String
  )

  /** A step started: one model call, which produces one assistant message. */
  case StepStarted(session: String, model: Option[Model])

  /** A step ended, with the step's own (not cumulative) usage. */
  case StepEnded(session: String, usage: OpencodeEvent.StepUsage)

  case PermissionAsked(
      session: String,
      id: String,
      action: String,
      resources: List[String]
  )

  /** A `question` tool call asks the user; `fieldKey` names the answer. */
  case QuestionAsked(
      session: String,
      formId: String,
      fieldKey: String,
      question: String
  )

  /** Terminal frames: the session's agent stopped running. */
  case Succeeded(session: String)
  case Failed(session: String, message: String)
  case Ignored

  /** The session this event belongs to; `None` for [[Ignored]]. */
  def sessionId: Option[String] = this match
    case TextDelta(s, _)             => Some(s)
    case ReasoningDelta(s, _)        => Some(s)
    case ToolNamed(s, _, _)          => Some(s)
    case ToolCalled(s, _, _)         => Some(s)
    case ToolFinished(s, _, _, _)    => Some(s)
    case StepStarted(s, _)           => Some(s)
    case StepEnded(s, _)             => Some(s)
    case PermissionAsked(s, _, _, _) => Some(s)
    case QuestionAsked(s, _, _, _)   => Some(s)
    case Succeeded(s)                => Some(s)
    case Failed(s, _)                => Some(s)
    case Ignored                     => None

private[opencode] object OpencodeEvent:

  case class Cache(read: Long = 0L, write: Long = 0L) derives JsonCodec

  case class Tokens(
      input: Long = 0L,
      output: Long = 0L,
      reasoning: Long = 0L,
      cache: Cache = Cache()
  ) derives JsonCodec

  case class StepUsage(tokens: Tokens, cost: Option[BigDecimal])

  /** Parse one SSE `data:` payload into an [[OpencodeEvent]]. Malformed JSON
    * propagates `JsonReaderException`; the caller decides whether to skip or
    * fail. Unknown event types and ones the decoder doesn't model become
    * [[OpencodeEvent.Ignored]].
    */
  def parse(json: String): OpencodeEvent =
    JsonCodec.readString[Envelope](json).`type` match
      case "session.text.delta" =>
        val d = JsonCodec.readString[DeltaFrame](json).data
        TextDelta(d.sessionID, d.delta)
      case "session.reasoning.delta" =>
        val d = JsonCodec.readString[DeltaFrame](json).data
        ReasoningDelta(d.sessionID, d.delta)
      case "session.tool.input.started" =>
        val d = JsonCodec.readString[ToolFrame](json).data
        // A call announced without a name stays unnamed; see the decoder.
        d.name.filter(_.nonEmpty).fold(Ignored)(ToolNamed(d.sessionID, d.id, _))
      case "session.tool.called" =>
        val d = JsonCodec.readString[ToolFrame](json).data
        ToolCalled(d.sessionID, d.id, d.input.fold("{}")(_.value))
      case "session.tool.success" =>
        val d = JsonCodec.readString[ToolFrame](json).data
        ToolFinished(d.sessionID, d.id, ok = true, contentText(d.content))
      case "session.tool.failed" =>
        val d = JsonCodec.readString[ToolFrame](json).data
        ToolFinished(
          d.sessionID,
          d.id,
          ok = false,
          d.error.map(errorMessage).getOrElse(contentText(d.content))
        )
      case "session.step.started" =>
        val d = JsonCodec.readString[StepFrame](json).data
        StepStarted(d.sessionID, d.model.map(_.toModel))
      case "session.step.ended" =>
        val d = JsonCodec.readString[StepFrame](json).data
        StepEnded(d.sessionID, StepUsage(d.tokens.getOrElse(Tokens()), d.cost))
      case "permission.asked" =>
        val d = JsonCodec.readString[PermissionFrame](json).data
        PermissionAsked(d.sessionID, d.id, d.action, d.resources)
      case "form.created" =>
        parseForm(JsonCodec.readString[FormFrame](json).data.form)
      case "session.execution.succeeded" =>
        Succeeded(JsonCodec.readString[ExecutionFrame](json).data.sessionID)
      case "session.execution.failed" =>
        val d = JsonCodec.readString[ExecutionFrame](json).data
        Failed(
          d.sessionID,
          d.error.map(errorMessage).getOrElse("session execution failed")
        )
      case "session.execution.interrupted" =>
        val d = JsonCodec.readString[ExecutionFrame](json).data
        Failed(
          d.sessionID,
          s"session interrupted (${d.reason.getOrElse("unknown reason")})"
        )
      case _ => Ignored

  /** Only a `question` tool's form is a question for the user; its first field
    * carries the question.
    */
  private def parseForm(form: Form): OpencodeEvent =
    (form.metadata.flatMap(_.kind), form.fields.headOption) match
      case (Some("question"), Some(field)) =>
        QuestionAsked(
          form.sessionID,
          form.id,
          field.key,
          field.description.orElse(field.title).getOrElse("")
        )
      case _ => Ignored

  private def contentText(content: List[Content]): String =
    content.flatMap(_.text).mkString("\n")

  /** The human-readable text of an error payload (`{type, message, …}`),
    * falling back to the raw JSON.
    */
  private[opencode] def errorMessage(error: RawJson): String =
    scala.util
      .Try(JsonCodec.readString[ErrorBody](error.value))
      .toOption
      .flatMap(_.message)
      .filter(_.nonEmpty)
      .getOrElse(error.value)

  // --- Wire shapes (only the fields the decoder inspects) ---

  private case class Envelope(`type`: String) derives JsonCodec

  private case class DeltaData(sessionID: String, delta: String = "")
      derives JsonCodec

  private case class Content(text: Option[String] = None) derives JsonCodec

  private case class ToolData(
      sessionID: String,
      id: String,
      name: Option[String] = None,
      input: Option[RawJson] = None,
      content: List[Content] = Nil,
      error: Option[RawJson] = None
  ) derives JsonCodec

  private case class StepData(
      sessionID: String,
      model: Option[ModelRead] = None,
      tokens: Option[Tokens] = None,
      cost: Option[BigDecimal] = None
  ) derives JsonCodec

  private case class PermissionData(
      sessionID: String,
      id: String,
      action: String,
      resources: List[String] = Nil
  ) derives JsonCodec

  private case class FormMetadata(kind: Option[String] = None) derives JsonCodec

  private case class FormField(
      key: String,
      title: Option[String] = None,
      description: Option[String] = None
  ) derives JsonCodec

  private case class Form(
      id: String,
      sessionID: String,
      metadata: Option[FormMetadata] = None,
      fields: List[FormField] = Nil
  ) derives JsonCodec

  private case class FormData(form: Form) derives JsonCodec

  private case class ExecutionData(
      sessionID: String,
      error: Option[RawJson] = None,
      reason: Option[String] = None
  ) derives JsonCodec

  private case class DeltaFrame(data: DeltaData) derives JsonCodec
  private case class ToolFrame(data: ToolData) derives JsonCodec
  private case class StepFrame(data: StepData) derives JsonCodec
  private case class PermissionFrame(data: PermissionData) derives JsonCodec
  private case class FormFrame(data: FormData) derives JsonCodec
  private case class ExecutionFrame(data: ExecutionData) derives JsonCodec

  private case class ErrorBody(message: Option[String] = None) derives JsonCodec
