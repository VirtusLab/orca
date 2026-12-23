package orca.review

import orca.json.{JsonData, given}
import orca.plan.Title

/** A finding rejected as not a problem — by the fixer, or by the scope arbiter
  * at triage — with its reason. Resolved, so not an [[OpenFinding]]: it reaches
  * later reviewers, the scope arbiter and the run output, never the PR body. A
  * reviewer that disagrees reports it again by its `id`
  * ([[ReviewFinding.reopens]]).
  */
case class RejectedFinding(
    id: FindingId,
    title: Title,
    location: Option[Location],
    reason: String
) derives JsonData:
  private[review] def defect: Defect = Defect.of(title, location)

  private[review] def entryLine: EntryLine =
    EntryLine(
      title = oneLine(title.value),
      location = location,
      reason = oneLine(reason)
    )
