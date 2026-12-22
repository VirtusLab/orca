package orca.review

import orca.json.{JsonData, given}

/** What reports gate findings in a review round: the lint gate, or a
  * [[ReviewCheck]] by its name.
  */
enum GateSource derives JsonData:
  case Lint
  case Check(name: String)

  /** The name shown for this source. */
  def describe: String = this match
    case Lint        => "lint"
    case Check(name) => name
