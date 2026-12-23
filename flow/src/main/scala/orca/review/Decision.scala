package orca.review

/** What the fixer or the scope arbiter decided about one finding.
  * [[RecordedFindings.settle]] says what each does to the record.
  */
private[review] enum Verdict:
  case Fixed

  /** The fixer's: real, but not fixed here. */
  case Declined(reason: String)

  /** The fixer's or the arbiter's: resolved without a change. */
  case NotAProblem(reason: String)

  /** The arbiter's: real, but out of scope. */
  case FollowUp(reason: String)

  /** The fixer didn't mention the finding, against its instructions. */
  case Unanswered

private[review] case class Decision(
    finding: IdentifiedFinding,
    verdict: Verdict
):
  def isFix: Boolean = verdict match
    case Verdict.Fixed => true
    case _             => false

  def isDeclined: Boolean = verdict match
    case Verdict.Declined(_) => true
    case _                   => false

  def isFollowUp: Boolean = verdict match
    case Verdict.FollowUp(_) => true
    case _                   => false

  def isNotAProblem: Boolean = verdict match
    case Verdict.NotAProblem(_) => true
    case _                      => false

  /** A rejection the reviewers may dispute. A gate can't: on unchanged code it
    * would only report the finding again.
    */
  def rejectsReviewerFinding: Boolean = isNotAProblem && finding.gate.isEmpty

/** An agent's reply, resolved against the findings it was handed: each is
  * either `answered` or `unanswered`, once, in the order handed.
  *
  * `unknownIds` is what the agent named that it was not handed — worth
  * announcing, since it means the reply is degraded.
  */
private[review] case class Answers[V](
    answered: List[(IdentifiedFinding, V)],
    unanswered: List[IdentifiedFinding],
    unknownIds: List[FindingId]
)

private[review] object Answers:
  /** `claims` in order of precedence: the first for an id wins. */
  def resolve[V](
      handed: List[IdentifiedFinding],
      claims: List[(FindingId, V)]
  ): Answers[V] =
    val claimById = claims.distinctBy((id, _) => id).toMap
    val (answered, unanswered) =
      handed.partitionMap(f => claimById.get(f.id).map(f -> _).toLeft(f))
    val handedIds = handed.map(_.id).toSet
    Answers(
      answered = answered,
      unanswered = unanswered,
      unknownIds = claims.map((id, _) => id).distinct.filterNot(handedIds)
    )
