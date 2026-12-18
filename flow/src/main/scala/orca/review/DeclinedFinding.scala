package orca.review

import orca.json.{JsonData, given}
import orca.plan.Title

/** One finding the fixer refused on a turn — declined, out of scope or not a
  * problem — and the reason it gave. The wire shape the agent fills, so it
  * holds only what the agent can know: where the finding points is the
  * reviewer's, and [[FixOutcome.reconcile]] puts it back when it resolves the
  * echo to the [[ReviewFinding]] that was handed out.
  */
private[review] case class DeclinedFinding(title: Title, reason: String)
    derives JsonData
