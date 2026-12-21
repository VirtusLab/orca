package orca.pr

import orca.FlowContext
import orca.events.OrcaEvent
import orca.review.{OpenFinding, OpenFindings}

/** `body`, then an "Open review findings" section naming what a review loop
  * left open, so a PR whose review did not come back clean says so: whether the
  * review was skipped, then one bullet per entry, its title and the reason it
  * is still open, verbatim from the loop, not reworded by any model, and where
  * it points when the reviewer that reported it named a place. Findings the
  * fixer judged out of scope ([[orca.review.OpenReason.OutOfScope]]) go under
  * "Follow-ups" instead, in the same shape; findings it rejected as not a
  * problem are left out, except a lint or check finding no later gate run
  * cleared ([[orca.review.OpenReason.NotAProblemButFailing]]), which is open.
  * Each section is omitted when it has nothing, and `body` is unchanged when
  * both are.
  *
  * The single home for the assembly — [[openPrFromBranch]], [[openPrIfGitHub]]
  * and a flow writing its own body (`gh.updatePr`) all go through it.
  */
def bodyWithOpenFindings(body: String, open: OpenFindings): String =
  openFindingsSection(open).fold(body)(section => s"$body\n\n$section")

/** Prints `open` to the run output as one `Step` holding the same sections the
  * PR body gets; nothing when nothing is open and the review ran.
  *
  * [[openPrFromBranch]] and [[openPrIfGitHub]] call it before their PR step, so
  * a failed PR still leaves the findings in the output. A flow that writes its
  * own PR body calls it the same way.
  */
def reportOpenFindings(open: OpenFindings)(using ctx: FlowContext): Unit =
  openFindingsSection(open).foreach(s => ctx.emit(OrcaEvent.Step(s)))

/** The "Open review findings" and "Follow-ups" sections, or `None` when nothing
  * is open and the review ran.
  */
private[pr] def openFindingsSection(open: OpenFindings): Option[String] =
  Option.when(!open.isEmpty):
    val (followUps, otherOpenFindings) =
      open.findings.partition(_.reason.isFollowUp)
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
    val followUpSection = Option.when(followUps.nonEmpty):
      "## Follow-ups\n\nReal findings the fixer judged outside what this " +
        s"change was asked to do:\n\n${bullets(followUps)}"
    (openSection :: followUpSection :: Nil).flatten.mkString("\n\n")

private def bullets(findings: List[OpenFinding]): String =
  findings
    .map: f =>
      val where = f.location.fold("")(l => s" (`${l.text}`)")
      val reason = f.reasonLine
      if reason.isEmpty then s"- ${f.titleLine}$where"
      else s"- ${f.titleLine}$where — $reason"
    .mkString("\n")
