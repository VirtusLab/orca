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
    declined: List[DeclinedFinding],
    outOfScope: List[DeclinedFinding],
    notAProblem: List[DeclinedFinding]
) derives JsonData

/** One finding the fixer refused on a turn — declined, out of scope or not a
  * problem — and the reason it gave. The wire shape the agent fills, so it
  * holds only what the agent can know: where the finding points is the
  * reviewer's, and [[FixOutcome.reconcile]] puts it back when it resolves the
  * echo to the [[ReviewFinding]] that was handed out.
  */
private[review] case class DeclinedFinding(title: Title, reason: String)
    derives JsonData

/** A handed finding the fixer rejected as not a problem, with its reason. Keeps
  * the whole finding: its id is what leaves the open set, and its key tells a
  * reviewer's finding from a gate's.
  */
private[review] case class NotAProblem(
    finding: IdentifiedFinding,
    reason: String
):
  def rejected: RejectedFinding =
    RejectedFinding(finding.finding.title, finding.finding.location, reason)

/** A [[FixOutcome]] resolved against the findings the fixer was handed, so
  * every handed finding is in exactly one bucket and no echo is counted twice.
  *
  * `declined`, `outOfScope` and `unaccounted` are whole findings once resolved,
  * so a caller recording one as an [[OpenFinding]] still knows its id and where
  * it points. `notAProblem` is resolved like `fixed`: it leaves the open set.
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
    outOfScope: List[OpenFinding],
    notAProblem: List[NotAProblem],
    unaccounted: List[IdentifiedFinding],
    unresolvedEchoes: List[String]
):
  /** The findings the turn refused but that stay open: declined and out of
    * scope.
    */
  def refusedOpen: List[OpenFinding] = declined ++ outOfScope

  /** What the turn leaves open: [[refusedOpen]], plus every finding it did not
    * report on, recorded with `unaccountedReason`.
    */
  def stillOpen(unaccountedReason: OpenReason): List[OpenFinding] =
    refusedOpen ++ unaccounted.map(_.open(unaccountedReason))

  /** The ids the turn took out of the open set: fixed or not a problem. */
  def resolved: Set[FindingId] =
    fixed.toSet ++ notAProblem.map(_.finding.id)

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
    PromptResource.load("/orca/review/prompts/fix-reply.md")

  /** Resolve `outcome`'s echoed entries back to the findings in `handed`.
    *
    * An echo resolves by the [[FixRequest]] key it starts with, then by exact
    * title, then by a title matched case- and whitespace-insensitively, and
    * last by the sole title the echo extends past a non-alphanumeric separator
    * — the shape of a keyless echo carrying the fix prompt's "which alternative
    * was taken" suffix. A key names one finding; a title names every handed
    * finding with it, as the echo cannot tell them apart — except a
    * not-a-problem echo, which must name one defect, since it takes the finding
    * out of the open set; one naming several stays unresolved. Each handed
    * finding takes at most one verdict, so a paraphrase cannot record one real
    * finding twice: fixed, then declined, then out of scope, then not a problem
    * — the verdict that keeps a finding most visible wins.
    */
  private[review] def reconcile(
      handed: List[IdentifiedFinding],
      outcome: FixOutcome
  ): ReconciledFixOutcome =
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
    def resolve(echo: String): List[IdentifiedFinding] =
      val text = echo.trim
      (handed.find(h => startsWithKey(text, h.keyed.key)).toList
        #:: handed.filter(_.finding.title.value == text)
        #:: titled(normalisedTitle(text))
        #:: bySuffixedTitle(text)
        #:: LazyList.empty).find(_.nonEmpty).getOrElse(Nil)

    // One claim per verdict, in precedence order: each takes the ids no
    // higher verdict claimed, and keeps the echoes `accept` left unresolved.
    // Buckets are keyed by id throughout, so two reviewers reporting the same
    // finding cannot land one copy in `declined` and the other in
    // `unaccounted`.
    def claim(
        echoes: List[(String, String)],
        claimedAbove: Set[FindingId],
        accept: List[IdentifiedFinding] => List[IdentifiedFinding]
    ): Claim =
      val resolved =
        echoes.map((echo, reason) => (echo, accept(resolve(echo)), reason))
      Claim(
        entries = resolved
          .flatMap((_, matched, reason) => matched.map(_ -> reason))
          .filterNot((h, _) => claimedAbove(h.id))
          .distinctBy((h, _) => h.id),
        unresolved = resolved.collect { case (echo, Nil, _) => echo }
      )
    def refusals(entries: List[DeclinedFinding]): List[(String, String)] =
      entries.map(e => (e.title.value, e.reason))
    // A rejection takes a finding out of the open set, so a title echo naming
    // several defects resolves none of them rather than all.
    def oneDefect(matched: List[IdentifiedFinding]): List[IdentifiedFinding] =
      if matched.map(_.id).distinct.size == 1 then matched else Nil

    val fixed =
      claim(outcome.fixed.map(t => (t.value, "")), Set.empty, identity)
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
    val claims = List(fixed, declined, outOfScope, notAProblem)

    ReconciledFixOutcome(
      fixed = fixed.entries.map((h, _) => h.id),
      declined = declined.entries.map((h, reason) =>
        h.open(OpenReason.Declined(reason))
      ),
      outOfScope = outOfScope.entries.map((h, reason) =>
        h.open(OpenReason.OutOfScope(reason))
      ),
      notAProblem = notAProblem.entries.map(NotAProblem(_, _)),
      unaccounted = handed.distinctBy(_.id).filterNot(h => claimed(h.id)),
      unresolvedEchoes = claims.flatMap(_.unresolved)
    )

  /** What one verdict's echoes resolved to: the findings it claimed, each with
    * the fixer's reason, and the echoes that resolved to none.
    */
  private case class Claim(
      entries: List[(IdentifiedFinding, String)],
      unresolved: List[String]
  ):
    def ids: Set[FindingId] = entries.map((h, _) => h.id).toSet

  // A key only matches when the echo doesn't continue it with another digit —
  // otherwise `I1.1` would claim a reply naming `I1.10` — or with a letter.
  private def startsWithKey(echo: String, key: String): Boolean =
    echo.startsWith(key) &&
      (echo.length == key.length || !echo.charAt(key.length).isLetterOrDigit)
