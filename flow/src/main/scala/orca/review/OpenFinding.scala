package orca.review

import orca.json.{JsonData, given}
import orca.plan.Title
import orca.util.TextUtil

/** Why a finding is still open when the run ends. [[describe]] is the sentence
  * shown in the PR body and when a review ends.
  */
enum OpenReason derives JsonData:
  /** The fixer judged the finding real but could not fix it here, in `text`,
    * its own words.
    */
  case Declined(text: String)

  /** A follow-up: the scope arbiter judged the finding real but out of scope,
    * in `text`, its own words.
    */
  case OutOfScope(text: String)

  /** The fixer neither fixed nor refused it. */
  case Unaccounted

  /** A round after the last of `max` fix turns still reported it. */
  case CapReached(max: Int)

  /** A gate reported it, and the fixer judged it not a problem, in `text`, its
    * own words.
    */
  case NotAProblemButFailing(text: String)

  /** A flow's own review policy left it open, in `text`, the flow's words. */
  case Custom(text: String)

  private[orca] def isFollowUp: Boolean = this match
    case OutOfScope(_) => true
    case _             => false

  def describe: String = this match
    case Declined(text)   => text
    case OutOfScope(text) => text
    case Unaccounted      => "fixer did not report on it"
    case CapReached(max)  =>
      s"still reported after ${TextUtil.pluralize(max, "fix turn")}"
    case NotAProblemButFailing(text) =>
      s"still failing; the fixer judged it not a problem: $text"
    case Custom(text) => text

/** A finding left unresolved. `location` is `None` when its reporter named no
  * place. `gate` is the gate that reported it, `None` for a finding of a
  * reviewer or of the flow itself.
  */
case class OpenFinding(
    id: FindingId,
    title: Title,
    reason: OpenReason,
    location: Option[Location],
    gate: Option[GateSource]
) derives JsonData:
  /** The title on one line: a model can write it with line breaks. */
  def titleLine: String = oneLine(title.value)

  /** The reason on one line, after the name of the gate, if one reported the
    * finding.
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
