package orca.review

import orca.json.{JsonData, given}
import orca.plan.Title

/** A reviewer's finding the fixer or the scope arbiter judged not a problem,
  * and why. Resolved, so not an [[OpenFinding]]: later reviewers and the run
  * output show it, the PR body never does.
  */
case class RejectedFinding(
    id: FindingId,
    title: Title,
    location: Option[Location],
    reason: String
) derives JsonData:
  private[review] def entryLine: EntryLine =
    EntryLine(
      title = oneLine(title.value),
      location = location,
      reason = oneLine(reason)
    )
