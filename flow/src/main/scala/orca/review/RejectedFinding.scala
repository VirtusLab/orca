package orca.review

import orca.json.{JsonData, given}
import orca.plan.Title

/** A finding the fixer rejected as not a problem — a false positive, already
  * handled, or in conflict with a finding it fixed — with its reason. Resolved,
  * so not an [[OpenFinding]]: it reaches later reviewers and the run output,
  * never the PR body.
  */
case class RejectedFinding(
    title: Title,
    location: Option[Location],
    reason: String
) derives JsonData:
  /** [[title]] as one line, like [[OpenFinding.titleLine]]. */
  private[review] def titleLine: String = oneLine(title.value)

  /** [[reason]] as one line, like [[OpenFinding.reasonLine]]. */
  private[review] def reasonLine: String = oneLine(reason)
