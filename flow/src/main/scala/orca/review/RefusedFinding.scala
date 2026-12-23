package orca.review

import orca.json.{JsonData, given}

/** One finding the fixer refused on a turn — declined or not a problem — and
  * the reason it gave.
  */
private[review] case class RefusedFinding(id: FindingId, reason: String)
    derives JsonData
