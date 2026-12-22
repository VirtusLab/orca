package orca.review

import orca.{FlowContext, InStage}
import orca.agents.{Agent, Announce, PromptEvent}
import orca.effect.Host
import orca.events.OrcaEvent
import orca.json.{JsonData, given}
import orca.plan.Title
import orca.util.{PromptResource, TextUtil}

import orca.prelude.NonFatal

/** One backlog ticket filed from the run's follow-ups: a one-line title, a
  * sentence or two on what to do, and the follow-ups it covers, never none.
  */
case class FollowUpTicket(
    title: Title,
    description: String,
    findings: List[OpenFinding]
) derives JsonData

/** A follow-up the code as the run leaves it already settles, with why. */
case class SettledFollowUp(finding: OpenFinding, reason: String)
    derives JsonData

/** A run's follow-ups ([[OpenReason.OutOfScope]]) as backlog tickets: each
  * follow-up is in exactly one ticket or in `settled`.
  */
case class FollowUpTickets(
    tickets: List[FollowUpTicket],
    settled: List[SettledFollowUp]
) derives JsonData

object FollowUpTickets:
  /** One ticket per follow-up in `open`, titled as the finding and described by
    * the reason it was made a follow-up.
    */
  def oneEach(open: OpenFindings): FollowUpTickets =
    FollowUpTickets(followUpsOf(open).map(single), settled = Nil)

  /** Whether `open` has enough follow-ups for [[consolidateFollowUps]] to ask
    * an agent: a single follow-up has nothing to be grouped with.
    */
  private[orca] def worthConsolidating(open: OpenFindings): Boolean =
    followUpsOf(open).sizeIs > 1

  private[review] def single(f: OpenFinding): FollowUpTicket =
    FollowUpTicket(Title(f.titleLine), f.reasonLine, List(f))

  private[review] def followUpsOf(open: OpenFindings): List[OpenFinding] =
    open.findings.filter(_.reason.isFollowUp)

/** One ticket as the agent words it, naming its follow-ups by label. */
private[review] case class TicketDraft(
    title: String,
    description: String,
    findings: List[String]
) derives JsonData

/** A follow-up the agent finds settled, by label, with why. */
private[review] case class SettledDraft(finding: String, reason: String)
    derives JsonData

/** The agent's reply to [[consolidateFollowUps]]. */
private[review] case class TicketDrafts(
    tickets: List[TicketDraft],
    settled: List[SettledDraft]
) derives JsonData

private[review] object TicketDrafts:
  given Announce[TicketDrafts] = Announce.from(_ => "")

  /** How the reply must be worded to be matched back. Sent after the caller's
    * instructions, which can be replaced.
    */
  val ReplyFormat: String =
    PromptResource.load("/orca/review/prompts/follow-up-tickets-reply.md")

  /** `followUps` with the labels the agent names them by: `F1`, `F2`, … in
    * order. A [[FindingId]] is unique only within one review loop, and a flow
    * can pass several loops' follow-ups.
    */
  def labelled(followUps: List[OpenFinding]): List[(String, OpenFinding)] =
    followUps.zipWithIndex.map((f, i) => s"F${i + 1}" -> f)

  /** `drafts` matched back to `followUps` by the label each entry starts with,
    * optionally bracketed. A follow-up named by a ticket and as settled stays
    * in the ticket, so a wrong "settled" never hides it; a follow-up named by
    * two tickets stays in the first. A ticket naming no follow-up it was given
    * is dropped, and every follow-up the reply missed becomes a ticket of its
    * own. Also returns the entries that matched no label.
    */
  def resolve(
      followUps: List[OpenFinding],
      drafts: TicketDrafts
  ): (FollowUpTickets, List[String]) =
    val byPosition = followUps.toVector
    val labels = labelled(followUps).map(_._1).zipWithIndex
    def position(entry: String): Option[Int] =
      val text = entry.trim.stripPrefix("[").trim
      labels.collectFirst:
        case (label, i) if FixOutcome.startsWithKey(text, label) => i
    val (tickets, ticketed) =
      drafts.tickets.foldLeft((List.empty[FollowUpTicket], Set.empty[Int])):
        case ((acc, taken), draft) =>
          val covered =
            draft.findings.flatMap(position).distinct.filterNot(taken)
          if covered.isEmpty then (acc, taken)
          else
            val ticket = FollowUpTicket(
              Title(oneLine(draft.title)),
              oneLine(draft.description),
              covered.map(byPosition)
            )
            (ticket :: acc, taken ++ covered)
    val settled = drafts.settled
      .flatMap(s => position(s.finding).map(_ -> oneLine(s.reason)))
      .filterNot((i, _) => ticketed(i))
      .distinctBy(_._1)
    val accounted = ticketed ++ settled.map(_._1)
    val missed = byPosition.indices
      .filterNot(accounted)
      .map(i => FollowUpTickets.single(byPosition(i)))
    val unmatched =
      (drafts.tickets.flatMap(_.findings) ++ drafts.settled.map(_.finding))
        .filter(position(_).isEmpty)
    (
      FollowUpTickets(
        tickets.reverse ++ missed,
        settled.map((i, reason) => SettledFollowUp(byPosition(i), reason))
      ),
      unmatched
    )

/** File `open`'s follow-ups ([[OpenReason.OutOfScope]]) as backlog tickets with
  * one read-only call to `agent`, in the voice of the project's maintainer:
  * follow-ups that are one piece of work share a ticket, and those the code as
  * it stands already settles are listed apart, with why.
  *
  * Never loses a follow-up: one the reply does not place gets a ticket of its
  * own, and when the call fails the result is [[FollowUpTickets.oneEach]], with
  * a line in the run output saying so. No call is made unless
  * [[FollowUpTickets.worthConsolidating]]; the follow-ups then come back one
  * ticket each.
  */
def consolidateFollowUps(
    open: OpenFindings,
    agent: Agent[?],
    instructions: String = ReviewLoopPrompts.FollowUpTickets
)(using ctx: FlowContext, ev: InStage, host: Host): FollowUpTickets =
  if !FollowUpTickets.worthConsolidating(open) then
    FollowUpTickets.oneEach(open)
  else
    val followUps = FollowUpTickets.followUpsOf(open)
    val prompt =
      s"$instructions\n\n${TicketDrafts.ReplyFormat}\n\n" +
        s"The follow-ups, each with its label in brackets:\n" +
        ReviewLoopPrompts.labelledFindingLines(TicketDrafts.labelled(followUps))
    ReviewLogging.followUpTickets(prompt)
    try
      val drafts = agent.withReadOnly
        .withName("follow-up-tickets")
        .resultAs[TicketDrafts]
        .autonomous
        .run(prompt, PromptEvent.Suppress)
      val (tickets, unmatched) = TicketDrafts.resolve(followUps, drafts)
      if unmatched.nonEmpty then
        ctx.emit(
          OrcaEvent.Step(
            s"Follow-up tickets named ${unmatched.mkString(", ")}, " +
              "which matched no follow-up"
          )
        )
      tickets
    catch
      case NonFatal(e) =>
        ReviewLogging.followUpTicketsFailed(e)
        val reason = TextUtil.throwableMessage(e, firstLineOnly = true)
        ctx.emit(
          OrcaEvent.Step(
            s"could not group the follow-ups into tickets ($reason); " +
              "listing one ticket per follow-up"
          )
        )
        FollowUpTickets.oneEach(open)
