package orca.backend

import orca.events.{OrcaEvent, OrcaListener}
import orca.agents.{AutoApprove, BackendTag}
import orca.effect.Host

/** Drains a [[LiveTurn]] for the autonomous path, returning the awaited
  * `AgentResult`. Display events reach `events` through [[ObservedTurn]], as on
  * the interactive path.
  *
  * The [[ChannelEvent]]s that reach this drain are answered explicitly to avoid
  * blocking the subprocess: `ApproveTool` is auto-denied and `UserQuestion`
  * auto-answered, both also surfacing as `OrcaEvent.Error`.
  */
private[backend] object AutonomousDrain:

  /** Why the tool wasn't already approved. The auto-approve set is blamed only
    * when the tool really is outside it: a backend that ignores orca's set
    * (opencode, whose own server config answers `permission.asked`) can ask
    * about a tool the set already lists.
    */
  private def denialCause(toolName: String, autoApprove: AutoApprove): String =
    autoApprove match
      case AutoApprove.Only(tools) if !tools.contains(toolName) =>
        "it is not in the auto-approve set"
      case _ => "the backend asked for approval itself"

  def drain[B <: BackendTag](
      live: LiveTurn[B],
      autoApprove: AutoApprove,
      events: OrcaListener = OrcaListener.noop
  )(using Host): AgentResult[B] =
    ObservedTurn(live, events).drain(
      answerUnattended(autoApprove, events)
    )

  private def answerUnattended(
      autoApprove: AutoApprove,
      events: OrcaListener
  )(event: ChannelEvent)(using Host): Unit = event match
    // Typed patterns: a `respond` bound by the extractor fails capture checking
    // (scala/scala3#27738).
    case approval: ChannelEvent.ApproveTool =>
      val toolName = approval.toolName
      // The backend blocks waiting for our decision and autonomous mode has no
      // user to ask, so deny and surface as an error; dropping would deadlock.
      val cause = denialCause(toolName, autoApprove)
      approval.respond(ApprovalDecision.Deny)
      events.onEvent(
        OrcaEvent.Error(
          s"Denied $toolName: $cause; autonomous mode cannot prompt"
        )
      )
      events.onEvent(OrcaEvent.ToolDenied(toolName, None))
    case question: ChannelEvent.UserQuestion =>
      // The ask_user MCP bridge isn't wired in autonomous mode (see
      // `TurnMode.Autonomous`), so this should be unreachable. If it
      // ever fires, the bridge thread is blocked on `respond` — unblock it
      // rather than leak the thread.
      question.respond("[autonomous mode: no user available to answer]")
      events.onEvent(
        OrcaEvent.Error(
          "ask_user fired during an autonomous call; auto-answered"
        )
      )
