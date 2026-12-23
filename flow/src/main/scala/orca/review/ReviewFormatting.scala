package orca.review

import orca.FlowContext
import orca.util.TextUtil

// What a review shows on screen.

/** `text` on one line: model-written titles and reasons can carry their own
  * line breaks, which would split a bullet.
  */
private[review] def oneLine(text: String): String =
  TextUtil.collapseWhitespace(text.trim)

/** One entry of a list of earlier findings, each part on one line. */
private[review] case class EntryLine(
    title: String,
    location: Option[Location],
    reason: String
)

/** Wrap width shared by every renderer here, so one run's output lines up. */
private val WrapWidth: Int = 74

/** Format a single finding as the body lines of a `Step`.
  *
  * Shape: `- F1 title ...wrapped...`, optionally followed by ` at file:line`
  * and a ` suggestion: …` line. The leading `- ` makes the finding a bullet
  * within a multi-finding body; outer indentation is added by the caller
  * (typically [[formatReviewerOutcome]]).
  *
  * The id is shown so that what the scope arbiter and the fixer name in their
  * prose ("Duplicate of F1") is a finding the reader can see.
  *
  * `description` is deliberately not rendered: the screen shows the short form,
  * and the fixer gets the long one from [[FixRequest]]'s own rendering.
  */
private[review] def formatFinding(identified: IdentifiedFinding): String =
  val finding = identified.finding
  val header = TextWrap.wrap(
    s"- ${identified.id.value} ${finding.title}",
    maxWidth = WrapWidth,
    continuation = "  "
  )
  val suggestion = finding.suggestion.map: s =>
    TextWrap.wrap(
      s"    suggestion: $s",
      maxWidth = WrapWidth,
      continuation = "      "
    )
  List(Some(header), locationLine(finding.location), suggestion).flatten
    .mkString("\n")

/** Where a finding points, as one indented line — shared by the display and the
  * fix prompt so a reader of either sees the same shape.
  */
private[review] def locationLine(location: Option[Location]): Option[String] =
  location.map(l => s"    at ${l.text}")

/** Format a reviewer's outcome as a `▶`-step body — heading line names the
  * reviewer + finding count, then bulleted finding details indented under it.
  * Clean reviews collapse to a single "<name>: 0 findings" line.
  */
private[review] def formatReviewerOutcome(
    reviewerName: String,
    findings: List[IdentifiedFinding]
): String =
  if findings.isEmpty then s"$reviewerName: 0 findings"
  else
    val header =
      s"$reviewerName: ${TextUtil.pluralize(findings.size, "finding")}"
    val bullets =
      findings.map(formatFinding).mkString("\n")
    s"$header\n$bullets"

/** The block a review loop prints when it stops: "Findings still open" and
  * "Follow-ups" ([[OpenReason.OutOfScope]]) partition `open`, then "Rejected as
  * not a problem" lists `notAProblem`. Each entry is a `- title` line, where it
  * points ([[locationLine]]) and its reason; a section with no entries is left
  * out, and `None` when all are.
  */
private[review] def formatOpenFindings(
    open: List[OpenFinding],
    notAProblem: List[RejectedFinding]
): Option[String] =
  val (followUps, otherOpenFindings) = open.partition(_.reason.isFollowUp)
  val sections = List(
    exitSection(
      "Findings still open",
      otherOpenFindings.map(_.entryLine)
    ),
    exitSection(
      "Follow-ups",
      followUps.map(_.entryLine)
    ),
    exitSection(
      "Rejected as not a problem",
      notAProblem.map(_.entryLine)
    )
  ).flatten
  Option.when(sections.nonEmpty)(sections.mkString("\n"))

/** One section of [[formatOpenFindings]], or `None` when `entries` is empty.
  */
private def exitSection(
    heading: String,
    entries: List[EntryLine]
): Option[String] =
  Option.when(entries.nonEmpty):
    val lines = entries.flatMap: entry =>
      val bullet = TextWrap.wrap(
        s"  - ${entry.title}",
        maxWidth = WrapWidth,
        continuation = "    "
      )
      val why = Option.when(entry.reason.nonEmpty)(
        TextWrap.wrap(
          s"    ${entry.reason}",
          maxWidth = WrapWidth,
          continuation = "    "
        )
      )
      List(Some(bullet), locationLine(entry.location), why).flatten
    (s"$heading (${entries.size}):" :: lines).mkString("\n")

private[review] def capExitMessage(maxFixTurns: Int): String =
  s"Reached max fix turns ($maxFixTurns)"

/** The headline for a round that found nothing for the fixer. Only the first
  * can say "No findings": later ones follow findings already on the screen.
  */
private[review] def cleanExitMessage(
    open: List[OpenFinding],
    round: Int
): String =
  if round == 1 && open.isEmpty then "No findings"
  else "No new findings"

private[review] val FixerHaltMessage: String =
  "Fixer reported no fixes; ending review"

private[review] val AllTriagedMessage: String =
  "Every new finding is a follow-up or not a problem; ending review"

private[review] val SinglePassMessage: String =
  "Fixes applied; not reviewing again"

/** Warn that the gates with a finding in `open`, if any, still fail: the
  * enclosing stage is about to commit a tree that later tasks build on.
  */
private def warnOfFailingGates(open: List[OpenFinding])(using
    FlowContext
): Unit =
  val failing = open.flatMap(_.gate).distinct
  if failing.nonEmpty then
    orca.display(
      "warning: still failing after the fix turn: " +
        failing.map(_.describe).mkString(", ") +
        " — the stage commits with these findings open"
    )

/** Announce the arbiter's and the fixer's `decisions` by count, whether another
  * review follows, and `unknownIds`: the ids the fixer named that it was not
  * handed.
  */
private[review] def announceFixTurn(
    decisions: List[Decision],
    unknownIds: List[FindingId],
    reviewersRunNext: Boolean
)(using FlowContext): Unit =
  if unknownIds.nonEmpty then
    orca.display(
      s"Fixer named ${unknownIds.map(_.value).mkString(", ")}, " +
        "which it was not handed"
    )
  val nextRound =
    if !reviewersRunNext then ""
    else if decisions.exists(_.isFix) then "; reviewing again after the fixes"
    else "; reviewing again to show the reviewers what was rejected"
  orca.display(
    s"Fixed ${decisions.count(_.isFix)}, " +
      s"declined ${decisions.count(_.isDeclined)}, " +
      s"follow-ups ${decisions.count(_.isFollowUp)}, " +
      s"not a problem ${decisions.count(_.isNotAProblem)}" +
      nextRound
  )
