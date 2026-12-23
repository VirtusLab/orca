package orca.review

import orca.agents.Announce
import orca.json.{JsonData, given}

/** Why a review never ran, so nothing it would have found is in the record. */
enum SkippedReview derives JsonData:
  /** The run recorded no starting commit to diff the whole-run review against.
    */
  case NoStartingCommit

  def describe: String = this match
    case NoStartingCommit =>
      "the run has no usable starting commit to diff against"

/** What `reviewAndFixLoop` and `reviewThenFix` return (one reviewer's report is
  * a [[ReviewResult]]). `openFindings`: what the review left open, one entry
  * per finding however many rounds reported it; when `skipped`, only what the
  * loop was seeded with. `notAProblem`: the findings rejected as not a problem,
  * for a later loop's reviewers.
  */
case class ReviewOutcome(
    openFindings: List[OpenFinding],
    skipped: Option[SkippedReview],
    notAProblem: List[RejectedFinding]
) derives JsonData:
  /** No open findings, follow-ups included, and the review ran. `notAProblem`
    * doesn't count: those findings are resolved, though they still reach the
    * run output and later reviewers.
    */
  def isEmpty: Boolean = openFindings.isEmpty && skipped.isEmpty

object ReviewOutcome:
  val empty: ReviewOutcome =
    ReviewOutcome(Nil, skipped = None, notAProblem = Nil)

  /** Silent — the fix loop prints these itself when it exits. */
  given Announce[ReviewOutcome] = Announce.from(_ => "")
