package orca.review

import orca.agents.Announce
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
  /** The fixer judged the finding real and in scope but could not fix it here,
    * in `text`, its own words. A finding in the always-report categories counts
    * as in scope ([[ReviewLoopPrompts.Fix]]).
    */
  case Declined(text: String)

  /** Real but outside what the user asked for: proposed by the fixer, confirmed
    * by the scope arbiter, whose reason `text` is. A follow-up, listed apart
    * from the other open findings.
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

  /** `sources` still report it after the fix turn scoped to what failed. */
  case StillFailing(sources: List[GateSource])

  /** The fixer judged it not a problem, in `text`, its own words, on the fix
    * turn that ended the review; `sources` reported it, and no gate ran after
    * that turn.
    */
  case NotAProblemButFailing(sources: List[GateSource], text: String)

  /** A flow's own review policy left it open, in `text`, the flow's words. */
  case Custom(text: String)

  /** An open finding recorded as a follow-up for the user, shown in its own
    * section rather than with the other open findings.
    */
  private[orca] def isFollowUp: Boolean = this match
    case OutOfScope(_) => true
    case _             => false

  def describe: String = this match
    case Declined(text)        => text
    case OutOfScope(text)      => text
    case NoFixes               => "fixer reported no fixes"
    case Unaccounted           => "fixer did not report on it"
    case CapReached(max)       => s"max fix turns ($max) reached"
    case StillFailing(sources) =>
      s"${sources.map(_.describe).mkString(", ")} still failing after the fix turn"
    case NotAProblemButFailing(sources, text) =>
      s"${sources.map(_.describe).mkString(", ")} failing; the fixer judged " +
        "it not a problem: " +
        text
    case Custom(text) => text

/** A finding the run ends without resolving, the reason recorded for it, and
  * where it points.
  *
  * Entries merge across rounds by `id`, so a finding re-reported under another
  * title is still one entry, and two findings sharing a title stay two.
  * `location` is what the reviewer that reported it gave, carried here so an
  * exit rounds later still points at the code; `None` where the reviewer named
  * no place.
  */
case class OpenFinding(
    id: FindingId,
    title: Title,
    reason: OpenReason,
    location: Option[Location]
) derives JsonData:
  /** A reviewer writes the title, so it can arrive with its own line breaks;
    * this is the form for a bullet that must not split.
    */
  def titleLine: String = oneLine(title.value)

  /** [[titleLine]] for the reason's prose, which can come from a model. */
  def reasonLine: String = oneLine(reason.describe)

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
      location
    )

/** Why a review never ran, so nothing it would have found is in the record. */
enum SkippedReview derives JsonData:
  /** The run recorded no starting commit to diff the whole-run review against.
    */
  case NoStartingCommit

  def describe: String = this match
    case NoStartingCommit =>
      "the run has no usable starting commit to diff against"

/** A review's result: in `findings`, what it left open, one entry per finding
  * however many rounds reported it; whether the review was skipped — in which
  * case `findings` holds only what the loop was seeded with; and in
  * `notAProblem`, the findings the fixer rejected, for a later loop's
  * reviewers.
  */
case class OpenFindings(
    findings: List[OpenFinding],
    skipped: Option[SkippedReview],
    notAProblem: List[RejectedFinding]
) derives JsonData:
  /** No open findings, follow-ups included, and the review ran — so the PR body
    * has nothing to add. `notAProblem` doesn't count: those findings are
    * resolved, though they still reach the run output and later reviewers.
    */
  def isEmpty: Boolean = findings.isEmpty && skipped.isEmpty

object OpenFindings:
  val empty: OpenFindings =
    OpenFindings(Nil, skipped = None, notAProblem = Nil)

  /** Silent — the fix loop prints these itself when it exits. */
  given Announce[OpenFindings] = Announce.from(_ => "")
