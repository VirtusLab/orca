package orca.review

import orca.agents.Announce
import orca.json.{JsonData, given}
import orca.util.PromptResource

/** What the fixing agent reports back per fix turn: the findings it fixed in
  * the code, and the findings it refused, each refusal with a reason — declined
  * (real, but not fixed here) or not a problem (the finding is wrong).
  *
  * The prompt requires every input finding to land in exactly one list, but a
  * fallible agent forgets or miscopies an id, so the raw reply is never read
  * directly: [[FixOutcome.reconcile]] maps it back onto the findings that were
  * handed out.
  */
private[review] case class FixOutcome(
    fixed: List[FindingId],
    declined: List[RefusedFinding],
    notAProblem: List[RefusedFinding]
) derives JsonData

/** A handed finding the fixer rejected as not a problem, with its reason. Keeps
  * the whole finding: a reviewer's leaves the open set by its id, a gate's
  * stays open.
  */
private[review] case class NotAProblem(
    finding: IdentifiedFinding,
    reason: String
):
  def rejected: RejectedFinding =
    finding.rejected(reason)

  /** This rejection of a gate's finding, recorded as still open. */
  def stillFailing: OpenFinding =
    finding.open(OpenReason.NotAProblemButFailing(reason))

/** A [[FixOutcome]] resolved against the findings the fixer was handed, so
  * every handed finding is in exactly one bucket, once.
  *
  * `declined` and `unaccounted` are whole findings once resolved, so a caller
  * recording one as an [[OpenFinding]] still knows its id and where it points.
  * `followUps` and `dropped` are the findings the scope arbiter triaged out of
  * the turn before the fixer saw them — as follow-ups, or closed as not a
  * problem; [[FixOutcome.reconcile]] leaves both empty. `notAProblem` is
  * resolved like `fixed`, except for a gate's finding, which stays open: only
  * the gate can clear it. `unaccounted` is what came back in no list; it
  * carries no reason, which belongs to the exit that records them, not to the
  * reconciliation. The fix prompt asks for every finding to be accounted for;
  * when one isn't, it is still open, so a loop halting here records it rather
  * than dropping it. A loop that goes on to another round leaves it out
  * instead: the reviewer's persistent session re-reports a forgotten finding
  * that is still real, and recording it here would report findings the next
  * round went on to fix.
  *
  * `unknownIds` is what the fixer named that it was not handed — left off the
  * books, and worth announcing, since it means the reply is degraded.
  */
private[review] case class ReconciledFixOutcome(
    fixed: List[FindingId],
    declined: List[OpenFinding],
    followUps: List[OpenFinding],
    dropped: List[RejectedFinding],
    notAProblem: List[NotAProblem],
    unaccounted: List[IdentifiedFinding],
    unknownIds: List[FindingId]
):
  private val (rejectedOfGates, rejectedOfReviewers) =
    notAProblem.partition(_.finding.gate.isDefined)

  /** The findings the turn refused but that stay open: declined, a gate's
    * rejected as not a problem, and the follow-ups.
    */
  def refusedOpen: List[OpenFinding] =
    declined ++ rejectedOfGates.map(_.stillFailing) ++ followUps

  /** What the turn leaves open: [[refusedOpen]], plus every finding it did not
    * report on, recorded with `unaccountedReason`.
    */
  def stillOpen(unaccountedReason: OpenReason): List[OpenFinding] =
    refusedOpen ++ unaccounted.map(_.open(unaccountedReason))

  /** The ids the turn took out of the open set: fixed, or a reviewer's rejected
    * as not a problem.
    */
  def resolved: Set[FindingId] =
    fixed.toSet ++ rejectedOfReviewers.map(_.finding.id)

  /** Every reviewer finding the turn rejected as not a problem: the arbiter's
    * closures, then the fixer's rejections.
    */
  def rejections: List[RejectedFinding] =
    dropped ++ rejectedOfReviewers.map(_.rejected)

  /** Whether the fixer was handed nothing: the scope arbiter triaged every
    * finding as a follow-up or closed it.
    */
  def nothingHanded: Boolean =
    fixed.isEmpty && declined.isEmpty && notAProblem.isEmpty &&
      unaccounted.isEmpty

private[review] object ReconciledFixOutcome:
  /** The outcome of a turn that handed the fixer nothing. */
  val empty: ReconciledFixOutcome =
    ReconciledFixOutcome(
      fixed = Nil,
      declined = Nil,
      followUps = Nil,
      dropped = Nil,
      notAProblem = Nil,
      unaccounted = Nil,
      unknownIds = Nil
    )

private[review] object FixOutcome:
  /** Silent — the fix loop already announces its outcome ("Fixed N, declined N,
    * ...") per fix turn; without this, the raw-payload fallback (ADR 0008)
    * would print the JSON on top of that line, since `FixOutcome` has no other
    * `Announce` instance to resolve to.
    */
  given Announce[FixOutcome] = Announce.from(_ => "")

  /** How the fixer must word its reply for [[reconcile]] to match it back. Sent
    * after the caller's fix instructions, which can be replaced.
    */
  val ReplyFormat: String =
    PromptResource
      .load("/orca/review/prompts/fix-reply.md")
      .replace("{{nameById}}", ReviewLoopPrompts.NameById)

  /** Resolve the ids `outcome` names to the findings in `handed`. Each handed
    * finding takes at most one verdict. A reported fix wins over any refusal,
    * since the code changed for the finding; declined wins over not a problem,
    * as it keeps the finding visible.
    */
  private[review] def reconcile(
      handed: List[IdentifiedFinding],
      outcome: FixOutcome
  ): ReconciledFixOutcome =
    def refusals(entries: List[RefusedFinding]): List[(FindingId, String)] =
      entries.map(e => (e.id, e.reason))

    // One claim per verdict, in precedence order.
    val fixed = claim(handed, outcome.fixed.map((_, ())), Set.empty)
    val declined = claim(handed, refusals(outcome.declined), fixed.ids)
    val notAProblem = claim(
      handed,
      refusals(outcome.notAProblem),
      fixed.ids ++ declined.ids
    )
    val claimed = fixed.ids ++ declined.ids ++ notAProblem.ids

    ReconciledFixOutcome(
      fixed = fixed.entries.map((h, _) => h.id),
      declined = declined.entries.map((h, reason) =>
        h.open(OpenReason.Declined(reason))
      ),
      followUps = Nil,
      dropped = Nil,
      notAProblem = notAProblem.entries.map(NotAProblem(_, _)),
      unaccounted = handed.filterNot(h => claimed(h.id)),
      unknownIds = fixed.unknown ++ declined.unknown ++ notAProblem.unknown
    )

  /** `verdicts`, one verdict's ids each with its payload, resolved against
    * `handed`, without the findings a higher verdict claimed (`claimedAbove`).
    * A finding named twice keeps its first payload.
    */
  private[review] def claim[P](
      handed: List[IdentifiedFinding],
      verdicts: List[(FindingId, P)],
      claimedAbove: Set[FindingId]
  ): Claim[P] =
    val byId = handed.map(h => h.id -> h).toMap
    val (unknown, known) = verdicts.partitionMap((id, payload) =>
      byId.get(id).map(_ -> payload).toRight(id)
    )
    Claim(
      entries = known
        .filterNot((h, _) => claimedAbove(h.id))
        .distinctBy((h, _) => h.id),
      unknown = unknown
    )

  /** The findings one verdict claimed, each with its payload — the reason given
    * with a refusal or ruling, nothing for a fix — and the ids it named that
    * were not handed out.
    */
  private[review] case class Claim[P](
      entries: List[(IdentifiedFinding, P)],
      unknown: List[FindingId]
  ):
    def ids: Set[FindingId] = entries.map((h, _) => h.id).toSet
