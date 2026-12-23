package orca.review

import orca.json.{JsonData, given}
import orca.plan.Title

/** Why a finding is still open when the run ends — one case per way the loops
  * leave one behind, plus [[OpenReason.Custom]] for what a flow records itself.
  * [[describe]] is the sentence a reader of the PR body or of the exit block
  * sees; only [[OpenReason.Declined]], [[OpenReason.OutOfScope]] and
  * [[OpenReason.NotAProblemButFailing]] take their words from a model, so a run
  * summary can count the rest by case.
  */
enum OpenReason derives JsonData:
  /** The fixer judged the finding real but could not fix it here, in `text`,
    * its own words.
    */
  case Declined(text: String)

  /** Real but out of scope: triaged as a follow-up by the scope arbiter, whose
    * reason `text` is. A follow-up, listed apart from the other open findings.
    */
  case OutOfScope(text: String)

  /** The fixer neither fixed nor refused it, on a turn that fixed nothing and
    * so ended the review ([[LoopShape.afterFix]] says when).
    */
  case NoFixes

  /** The fixer neither fixed nor refused it, on a turn that did fix something.
    * Only a single pass records this: a loop re-evaluates instead, and the
    * finding either comes back or is gone.
    */
  case Unaccounted

  /** The loop used up its `max` fix turns with the finding still reported.
    */
  case CapReached(max: Int)

  /** A gate still reports it after the fix turn scoped to what failed. */
  case StillFailing

  /** A gate reported it, and the fixer judged it not a problem, in `text`, its
    * own words. Open until the gate runs again.
    */
  case NotAProblemButFailing(text: String)

  /** A flow's own review policy left it open, in `text`, the flow's words. */
  case Custom(text: String)

  /** An open finding recorded as a follow-up for the user, shown in its own
    * section rather than with the other open findings.
    */
  private[orca] def isFollowUp: Boolean = this match
    case OutOfScope(_) => true
    case _             => false

  def describe: String = this match
    case Declined(text)              => text
    case OutOfScope(text)            => text
    case NoFixes                     => "fixer reported no fixes"
    case Unaccounted                 => "fixer did not report on it"
    case CapReached(max)             => s"max fix turns ($max) reached"
    case StillFailing                => "still failing after the fix turn"
    case NotAProblemButFailing(text) =>
      s"still failing; the fixer judged it not a problem: $text"
    case Custom(text) => text

/** A finding the run ends without resolving, the reason recorded for it, and
  * where it points.
  *
  * Entries merge across rounds by `id`, so a finding re-reported under another
  * title is still one entry, and two findings sharing a title stay two.
  * `location` is what the reviewer that reported it gave, carried here so an
  * exit rounds later still points at the code; `None` where the reviewer named
  * no place. `gate` is the gate that reported it, `None` for a finding of a
  * reviewer or of the flow itself.
  */
case class OpenFinding(
    id: FindingId,
    title: Title,
    reason: OpenReason,
    location: Option[Location],
    gate: Option[GateSource]
) derives JsonData:
  /** A reviewer writes the title, so it can arrive with its own line breaks;
    * this is the form for a bullet that must not split.
    */
  def titleLine: String = oneLine(title.value)

  /** [[titleLine]] for the reason's prose, which can come from a model, after
    * the name of the gate that reported the finding, if one did.
    */
  def reasonLine: String =
    oneLine(gate.fold("")(g => s"${g.describe}: ") + reason.describe)

  private[review] def defect: Defect = Defect.of(title, location)

  private[review] def entryLine: EntryLine =
    EntryLine(title = titleLine, location = location, reason = reasonLine)

object OpenFinding:
  /** A finding a flow's own review policy leaves open, for `reason` — so it
    * reaches the PR body ([[orca.pr.bodyWithOpenFindings]]) and a later loop's
    * reviewers (`priorReviews`) like a loop's own.
    */
  def custom(
      title: Title,
      reason: String,
      location: Option[Location]
  ): OpenFinding =
    OpenFinding(
      FindingId.custom(title, location),
      title,
      OpenReason.Custom(reason),
      location,
      gate = None
    )
