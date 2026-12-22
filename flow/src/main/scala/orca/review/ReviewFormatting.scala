package orca.review

import orca.util.TextUtil

// Rendering of review outcomes into `Step`-body text for the event log.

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
  * Shape: `- <key> title ...wrapped...`, optionally followed by ` at file:line`
  * and a ` suggestion: …` line. The leading `- ` makes the finding a bullet
  * within a multi-finding body; outer indentation is added by the caller
  * (typically [[formatReviewerOutcome]]).
  *
  * `key` is the [[KeyedFinding]] key the scope arbiter and the fixer are asked
  * to echo for this finding, shown so their prose names findings the reader can
  * see.
  *
  * `description` is deliberately not rendered: the screen shows the short form,
  * and the fixer gets the long one from [[FixRequest]]'s own rendering.
  */
private[review] def formatFinding(
    key: FindingKey,
    finding: ReviewFinding
): String =
  val header = TextWrap.wrap(
    s"- $key ${finding.title}",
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
  *
  * `findings` already carry the keys the fix turn will use
  * ([[KeyedFinding.forAgent]]).
  */
private[review] def formatReviewerOutcome(
    reviewerName: String,
    findings: List[KeyedFinding]
): String =
  if findings.isEmpty then s"$reviewerName: 0 findings"
  else
    val header =
      s"$reviewerName: ${TextUtil.pluralize(findings.size, "finding")}"
    val bullets =
      findings.map(k => formatFinding(k.key, k.finding)).mkString("\n")
    s"$header\n$bullets"

/** The block a review loop prints when it stops: "Findings still open" and
  * "Follow-ups" ([[OpenReason.OutOfScope]]) partition `open`, then "Rejected as
  * not a problem" lists `notAProblem`. Each entry is a `- title` line, where it
  * points ([[locationLine]]) and its reason; a section with no entries is left
  * out, and `None` when all are.
  *
  * Entries are named by title alone: a [[RejectedFinding]] has no id. An id
  * quoted in a reason is one shown when that finding was reported.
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
