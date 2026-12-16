package orca.backend.grok.jsonl

import orca.events.Usage
import orca.json.{JsonCodec, RawJson}

private[grok] enum EventType:
  case System, User, Thinking, Assistant, ToolCall, Result
  case Unknown(raw: String)

private[grok] object EventType:
  def parse(raw: String): EventType = raw match
    case "system"    => System
    case "user"      => User
    case "thinking"  => Thinking
    case "assistant" => Assistant
    case "tool_call" => ToolCall
    case "result"    => Result
    case other       => Unknown(other)

private[grok] enum Subtype:
  case Init, Delta, Started, Completed, Success
  case Unknown(raw: String)

private[grok] object Subtype:
  def parse(raw: String): Subtype = raw match
    case "init"      => Init
    case "delta"     => Delta
    case "started"   => Started
    case "completed" => Completed
    case "success"   => Success
    case other       => Unknown(other)

private[grok] enum ContentType:
  case Text
  case Unknown(raw: String)

private[grok] object ContentType:
  def parse(raw: String): ContentType = raw match
    case "text" => Text
    case other  => Unknown(other)

/** One line of `grok -p --output-format stream-json`, as the decoder needs it.
  * Tool payloads keep the whole line.
  */
private[grok] enum InboundEvent:
  case Init(sessionId: String, model: Option[String])
  case ThinkingDelta(text: String)
  case AssistantText(text: String)
  case ToolStarted(name: String, payload: String)
  case ToolCompleted(name: String, ok: Boolean, payload: String)
  case Result(text: Option[String], usage: Option[Usage], success: Boolean)
  case Ignored(kind: String)

private[grok] object InboundEvent:

  def parse(line: String): InboundEvent =
    val envelope = JsonCodec.readString[TopEnvelope](line)
    val subtype = Subtype.parse(envelope.subtype.getOrElse(""))
    (EventType.parse(envelope.`type`), subtype) match
      case (EventType.System, Subtype.Init) =>
        val w = JsonCodec.readString[InitWire](line)
        // grok writes `unknown` when it knows no model.
        Init(w.session_id, w.model.filter(_ != "unknown"))
      case (EventType.Thinking, Subtype.Delta) =>
        ThinkingDelta(
          JsonCodec.readString[ThinkingWire](line).text.getOrElse("")
        )
      case (EventType.Assistant, _) => AssistantText(assistantText(line))
      case (EventType.ToolCall, Subtype.Started) =>
        val (name, _) = tool(line)
        ToolStarted(name, line)
      case (EventType.ToolCall, Subtype.Completed) =>
        val (name, result) = tool(line)
        ToolCompleted(name, result.exists(_.contains("success")), line)
      case (EventType.Result, _) =>
        val w = JsonCodec.readString[ResultWire](line)
        Result(
          w.result,
          w.usage.map(usage),
          success = subtype == Subtype.Success && !w.is_error.contains(true)
        )
      case _ =>
        Ignored(s"${envelope.`type`}/${envelope.subtype.getOrElse("")}")

  private def assistantText(line: String): String =
    JsonCodec
      .readString[AssistantWire](line)
      .message
      .toList
      .flatMap(_.content.getOrElse(Nil))
      .flatMap: block =>
        ContentType.parse(block.`type`) match
          case ContentType.Text       => block.text
          case ContentType.Unknown(_) => None
      .mkString

  /** The tool's name and its `result` members. `tool_call` holds one key naming
    * the tool (`readToolCall`, `shellToolCall`, or `function` carrying a
    * `name`) beside timing fields.
    */
  private def tool(line: String): (String, Option[Map[String, RawJson]]) =
    val members = JsonCodec.readString[ToolWire](line).tool_call
    members
      .collectFirst:
        case ("function", body) =>
          val w = JsonCodec.readString[ToolBodyWire](body.value)
          (w.name.filter(_.nonEmpty).getOrElse("function"), w.result)
        case (key, body) if key.endsWith("ToolCall") =>
          val w = JsonCodec.readString[ToolBodyWire](body.value)
          (key.stripSuffix("ToolCall"), w.result)
      .getOrElse(
        throw new IllegalArgumentException(
          s"grok tool_call names no tool: ${members.keys.toList.sorted.mkString(", ")}"
        )
      )

  // grok's `inputTokens` is uncached input; the cache buckets are separate.
  private def usage(u: UsageWire): Usage =
    Usage(
      freshInputTokens = u.inputTokens.getOrElse(0L),
      cacheReadInputTokens = u.cacheReadTokens.getOrElse(0L),
      cacheWriteInputTokens = u.cacheWriteTokens.getOrElse(0L),
      outputTokens = u.outputTokens.getOrElse(0L),
      reasoningOutputTokens = u.reasoningTokens.getOrElse(0L),
      cost = None,
      apiCalls = None
    )

  private case class TopEnvelope(`type`: String, subtype: Option[String])
      derives JsonCodec
  private case class InitWire(session_id: String, model: Option[String])
      derives JsonCodec
  private case class ThinkingWire(text: Option[String]) derives JsonCodec
  private case class TextBlockWire(`type`: String, text: Option[String])
      derives JsonCodec
  private case class MessageWire(content: Option[List[TextBlockWire]])
      derives JsonCodec
  private case class AssistantWire(message: Option[MessageWire])
      derives JsonCodec
  private case class ToolWire(tool_call: Map[String, RawJson]) derives JsonCodec
  private case class ToolBodyWire(
      name: Option[String],
      result: Option[Map[String, RawJson]]
  ) derives JsonCodec
  private case class UsageWire(
      inputTokens: Option[Long],
      outputTokens: Option[Long],
      cacheReadTokens: Option[Long],
      cacheWriteTokens: Option[Long],
      reasoningTokens: Option[Long]
  ) derives JsonCodec
  private case class ResultWire(
      is_error: Option[Boolean],
      result: Option[String],
      usage: Option[UsageWire]
  ) derives JsonCodec
