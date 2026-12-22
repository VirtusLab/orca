package orca.pr

import orca.FlowContext
import orca.events.OrcaEvent
import orca.review.{
  FollowUpTicket,
  FollowUpTickets,
  Location,
  OpenFinding,
  OpenFindings
}

/** `body`, then an "Open review findings" section naming what a review loop
  * left open, so a PR whose review did not come back clean says so: whether the
  * review was skipped, then one bullet per entry, its title and the reason it
  * is still open, verbatim from the loop, not reworded by any model, and where
  * it points when the reviewer that reported it named a place. Then a
  * "Follow-ups" section listing `followUps`' tickets, each with where its
  * findings point, and one line naming the follow-ups the final code settles.
  * Each section is omitted when it has nothing, and `body` is unchanged when
  * both are; `notAProblem` is always left out.
  *
  * `followUps` is what [[orca.review.consolidateFollowUps]] or
  * [[FollowUpTickets.oneEach]] made of `open`; `open`'s own follow-ups are
  * rendered only through it.
  *
  * The single home for the assembly — [[openPrFromBranch]], [[openPrIfGitHub]]
  * and a flow writing its own body (`gh.updatePr`) all go through it.
  */
def bodyWithOpenFindings(
    body: String,
    open: OpenFindings,
    followUps: FollowUpTickets
): String =
  openFindingsSection(open, followUps).fold(body)(section =>
    s"$body\n\n$section"
  )

/** Prints `open` and `followUps` to the run output as one `Step` holding the
  * same sections the PR body gets; nothing when there is nothing to list and
  * the review ran.
  *
  * [[openPrFromBranch]] and [[openPrIfGitHub]] call it before their PR step, so
  * a failed PR still leaves the findings in the output. A flow that writes its
  * own PR body calls it the same way.
  */
def reportOpenFindings(open: OpenFindings, followUps: FollowUpTickets)(using
    ctx: FlowContext
): Unit =
  openFindingsSection(open, followUps).foreach(s => ctx.emit(OrcaEvent.Step(s)))

/** The "Open review findings" and "Follow-ups" sections, or `None` when both
  * are empty.
  */
private[pr] def openFindingsSection(
    open: OpenFindings,
    followUps: FollowUpTickets
): Option[String] =
  val otherOpenFindings = open.findings.filterNot(_.reason.isFollowUp)
  val skipped =
    open.skipped.map(s => s"The review did not run: ${s.describe}.")
  // "Left open", not "findings unfixed": the record also holds what stayed
  // open at the cap or still failed a check, alongside what was declined.
  val listed = Option.when(otherOpenFindings.nonEmpty):
    "What the run's review left open, each with the reason recorded — " +
      s"including findings the fixer declined:\n\n${bullets(otherOpenFindings)}"
  val openSection = Option.when(skipped.nonEmpty || listed.nonEmpty):
    (Some("## Open review findings") :: skipped :: listed :: Nil).flatten
      .mkString("\n\n")
  val tickets = Option.when(followUps.tickets.nonEmpty):
    "Review findings put in the backlog instead of being fixed in this " +
      "change, as tickets:\n\n" +
      ticketBullets(followUps.tickets)
  val settled = Option.when(followUps.settled.nonEmpty):
    "Settled by the final code: " +
      followUps.settled
        .map(s => s"${s.finding.titleLine} (${s.reason})")
        .mkString("; ") + "."
  val followUpSection = Option.when(tickets.nonEmpty || settled.nonEmpty):
    (Some("## Follow-ups") :: tickets :: settled :: Nil).flatten
      .mkString("\n\n")
  Option.when(openSection.nonEmpty || followUpSection.nonEmpty):
    (openSection :: followUpSection :: Nil).flatten.mkString("\n\n")

private def bullets(findings: List[OpenFinding]): String =
  findings
    .map: f =>
      val reason = f.reasonLine
      val head = s"- ${f.titleLine}${where(f.location.toList)}"
      if reason.isEmpty then head else s"$head — $reason"
    .mkString("\n")

private def ticketBullets(tickets: List[FollowUpTicket]): String =
  tickets
    .map: t =>
      val head = s"- ${t.title.value}${where(t.findings.flatMap(_.location))}"
      if t.description.isEmpty then head else s"$head — ${t.description}"
    .mkString("\n")

/** ` (`a:1`, `b`)`, or nothing when no location is named. */
private def where(locations: List[Location]): String =
  if locations.isEmpty then ""
  else locations.map(l => s"`${l.text}`").distinct.mkString(" (", ", ", ")")
