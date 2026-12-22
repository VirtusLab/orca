package orca.review

import orca.agents.Announce
import orca.json.{JsonData, given}
import orca.plan.Title
import orca.util.PromptResource

/** What the fixing agent reports back per fix turn: the findings it fixed in
  * the code, and the findings it refused, each refusal with a reason — declined
  * (real and in scope, but not fixed here), out of scope (real, but outside the
  * user's request) or not a problem (the finding is wrong). Each is named by
  * the per-turn key [[FixRequest]] gave it, followed by its title.
  *
  * The prompt requires every input finding to land in exactly one list, but a
  * fallible agent forgets or paraphrases, so the raw reply is never read
  * directly: [[FixOutcome.reconcile]] maps it back onto the findings that were
  * handed out.
  */
private[review] case class FixOutcome(
    fixed: List[Title],
    declined: List[RefusedFinding],
    outOfScope: List[RefusedFinding],
    notAProblem: List[RefusedFinding]
) derives JsonData

/** A handed finding the fixer rejected as not a problem, with its reason. Keeps
  * the whole finding: its id is what leaves the open set, and its origin tells
  * a reviewer's finding from a gate's.
  */
private[review] case class NotAProblem(
    finding: IdentifiedFinding,
    reason: String
):
  def rejected: RejectedFinding =
    RejectedFinding(finding.finding.title, finding.finding.location, reason)

  /** This rejection recorded as still open, as `sources` still fail on it. */
  def stillFailing(sources: List[GateSource]): OpenFinding =
    finding.open(OpenReason.NotAProblemButFailing(sources, reason))

/** A handed finding the fixer judged out of scope, with its reason: a proposal
  * the scope arbiter has yet to rule on ([[ScopeArbiter]]).
  */
private[review] case class OutOfScopeProposal(
    finding: IdentifiedFinding,
    fixerReason: String
)

/** A [[FixOutcome]] resolved against the findings the fixer was handed, so
  * every handed finding is in exactly one bucket, one entry per id, and no echo
  * is counted twice.
  *
  * `declined`, `outOfScope` and `unaccounted` are whole findings once resolved,
  * so a caller recording one as an [[OpenFinding]] still knows its id and where
  * it points. `outOfScope` holds the fixer's proposals, which the scope arbiter
  * turns into `followUps` or sends back; [[FixOutcome.reconcile]] leaves
  * `followUps` empty, and the arbitrated outcome has no proposals left.
  * `notAProblem` is resolved like `fixed`: it leaves the open set.
  * `unaccounted` is what came back in no list; it carries no reason, which
  * belongs to the exit that records them, not to the reconciliation. The fix
  * prompt asks for every finding to be accounted for; when one isn't, it is
  * still open, so a loop halting here records it rather than dropping it. A
  * loop that goes on to another round leaves it out instead: the reviewer's
  * persistent session re-reports a forgotten finding that is still real, and
  * recording it here would report findings the next round went on to fix.
  *
  * `unresolvedEchoes` is what the fixer named that matched no handed finding,
  * or a rejection naming several defects ([[FixOutcome.reconcile]]) — dropped
  * from the books, and worth announcing, since it means the reply is degraded.
  */
private[review] case class ReconciledFixOutcome(
    fixed: List[FindingId],
    declined: List[OpenFinding],
    outOfScope: List[OutOfScopeProposal],
    followUps: List[OpenFinding],
    notAProblem: List[NotAProblem],
    unaccounted: List[IdentifiedFinding],
    unresolvedEchoes: List[String]
):
  /** The findings the turn refused but that stay open: declined and the
    * follow-ups.
    */
  def refusedOpen: List[OpenFinding] = declined ++ followUps

  /** What the turn leaves open: [[refusedOpen]], plus every finding it did not
    * report on, recorded with `unaccountedReason`.
    */
  def stillOpen(unaccountedReason: OpenReason): List[OpenFinding] =
    refusedOpen ++ unaccounted.map(_.open(unaccountedReason))

  /** The ids the turn took out of the open set: fixed or not a problem. */
  def resolved: Set[FindingId] =
    fixed.toSet ++ notAProblem.map(_.finding.id)

  /** This outcome followed by `later`, the outcome of a reply about findings
    * this one does not hold.
    */
  def andThen(later: ReconciledFixOutcome): ReconciledFixOutcome =
    ReconciledFixOutcome(
      fixed = fixed ++ later.fixed,
      declined = declined ++ later.declined,
      outOfScope = outOfScope ++ later.outOfScope,
      followUps = followUps ++ later.followUps,
      notAProblem = notAProblem ++ later.notAProblem,
      unaccounted = unaccounted ++ later.unaccounted,
      unresolvedEchoes = unresolvedEchoes ++ later.unresolvedEchoes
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
      .replace("{{echoByKey}}", ReviewLoopPrompts.EchoByKey)

  /** Resolve `outcome`'s echoed entries back to the findings in `handed`.
    *
    * An echo resolves as [[matchEcho]] says; its last rule fits a keyless echo
    * carrying the fix prompt's "which alternative was taken" suffix. A title
    * names every handed finding with it, as the echo cannot tell them apart —
    * except a not-a-problem echo, which must name one defect, since it takes
    * the finding out of the open set; one naming several stays unresolved. Each
    * handed finding takes at most one verdict, so a paraphrase cannot record
    * one real finding twice. A reported fix wins over any refusal, since the
    * code changed for the finding; among refusals, the one that keeps the
    * finding most visible wins: declined, then out of scope, then not a
    * problem.
    */
  private[review] def reconcile(
      handed: List[IdentifiedFinding],
      outcome: FixOutcome
  ): ReconciledFixOutcome =
    // One claim per verdict, in precedence order: each takes the ids no
    // higher verdict claimed, and keeps the echoes `accept` left unresolved.
    // Buckets are keyed by id throughout, so two reviewers reporting the same
    // finding cannot land one copy in `declined` and the other in
    // `unaccounted`.
    def claim[P](
        echoes: List[(String, P)],
        claimedAbove: Set[FindingId],
        accept: List[IdentifiedFinding] => List[IdentifiedFinding]
    ): Claim[P] =
      val resolved =
        echoes.map((echo, payload) =>
          (echo, accept(matchEcho(handed, echo)), payload)
        )
      Claim(
        entries = resolved
          .flatMap((_, matched, payload) => matched.map(_ -> payload))
          .filterNot((h, _) => claimedAbove(h.id))
          .distinctBy((h, _) => h.id),
        unresolved = resolved.collect { case (echo, Nil, _) => echo }
      )
    def refusals(entries: List[RefusedFinding]): List[(String, String)] =
      entries.map(e => (e.title.value, e.reason))
    // A rejection takes a finding out of the open set, so a title echo naming
    // several defects resolves none of them rather than all.
    def oneDefect(matched: List[IdentifiedFinding]): List[IdentifiedFinding] =
      if matched.map(_.id).distinct.size == 1 then matched else Nil

    val fixed =
      claim(outcome.fixed.map(t => (t.value, ())), Set.empty, identity)
    val claimedThroughFixed = fixed.ids
    val declined =
      claim(refusals(outcome.declined), claimedThroughFixed, identity)
    val claimedThroughDeclined = claimedThroughFixed ++ declined.ids
    val outOfScope =
      claim(refusals(outcome.outOfScope), claimedThroughDeclined, identity)
    val claimedThroughOutOfScope = claimedThroughDeclined ++ outOfScope.ids
    val notAProblem =
      claim(refusals(outcome.notAProblem), claimedThroughOutOfScope, oneDefect)
    val claimed = claimedThroughOutOfScope ++ notAProblem.ids

    ReconciledFixOutcome(
      fixed = fixed.entries.map((h, _) => h.id),
      declined = declined.entries.map((h, reason) =>
        h.open(OpenReason.Declined(reason))
      ),
      outOfScope = outOfScope.entries.map(OutOfScopeProposal(_, _)),
      followUps = Nil,
      notAProblem = notAProblem.entries.map(NotAProblem(_, _)),
      unaccounted = handed.distinctBy(_.id).filterNot(h => claimed(h.id)),
      unresolvedEchoes = fixed.unresolved ++ declined.unresolved ++
        outOfScope.unresolved ++ notAProblem.unresolved
    )

  /** The findings of `handed` that `echo` names: by the [[FixRequest]] key it
    * starts with, then by exact title, then by a title matched case- and
    * whitespace-insensitively, and last by the sole title the echo extends past
    * a non-alphanumeric separator. A key names one finding; a title names every
    * handed finding with it.
    */
  private[review] def matchEcho(
      handed: List[IdentifiedFinding],
      echo: String
  ): List[IdentifiedFinding] =
    def titled(normalised: String): List[IdentifiedFinding] =
      handed.filter(h => normalisedTitle(h.finding.title.value) == normalised)

    // Titles can themselves contain " — ", so the echo is prefix-matched
    // against each full title rather than split at a separator; an echo
    // extending more than one distinct title stays unresolved rather than
    // guessed at.
    def bySuffixedTitle(text: String): List[IdentifiedFinding] =
      val echoNorm = normalisedTitle(text)
      handed
        .map(h => normalisedTitle(h.finding.title.value))
        .filter: t =>
          echoNorm.length > t.length && echoNorm.startsWith(t) &&
            !echoNorm.charAt(t.length).isLetterOrDigit
        .distinct match
        case List(only) => titled(only)
        case _          => Nil

    // The first rule that matches anything decides.
    val text = echo.trim
    (handed.find(h => startsWithKey(text, h.keyed.key)).toList
      #:: handed.filter(_.finding.title.value == text)
      #:: titled(normalisedTitle(text))
      #:: bySuffixedTitle(text)
      #:: LazyList.empty).find(_.nonEmpty).getOrElse(Nil)

  /** What one verdict's echoes resolved to: the findings it claimed, each with
    * its echo's payload — the fixer's reason for a refusal, nothing for a fix —
    * and the echoes that resolved to none.
    */
  private case class Claim[P](
      entries: List[(IdentifiedFinding, P)],
      unresolved: List[String]
  ):
    def ids: Set[FindingId] = entries.map((h, _) => h.id).toSet

  // A key only matches when the echo doesn't continue it with another digit —
  // otherwise `I1.1` would claim a reply naming `I1.10` — or with a letter.
  private def startsWithKey(echo: String, key: String): Boolean =
    echo.startsWith(key) &&
      (echo.length == key.length || !echo.charAt(key.length).isLetterOrDigit)
