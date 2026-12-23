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
  * directly: [[FixOutcome.decide]] maps it back onto the findings that were
  * handed out.
  */
private[review] case class FixOutcome(
    fixed: List[FindingId],
    declined: List[RefusedFinding],
    notAProblem: List[RefusedFinding]
) derives JsonData

private[review] object FixOutcome:
  /** Silent — the fix loop already announces its outcome ("Fixed N, declined N,
    * ...") per fix turn; without this, the raw-payload fallback (ADR 0008)
    * would print the JSON on top of that line, since `FixOutcome` has no other
    * `Announce` instance to resolve to.
    */
  given Announce[FixOutcome] = Announce.from(_ => "")

  /** How the fixer must word its reply for [[decide]] to match it back. Sent
    * after the caller's fix instructions, which can be replaced.
    */
  val ReplyFormat: String =
    PromptResource
      .load("/orca/review/prompts/fix-reply.md")
      .replace("{{nameById}}", ReviewLoopPrompts.NameById)

  /** One decision per finding in `handed`, and the ids `reply` names that are
    * not in it. A reported fix wins over any refusal, since the code changed
    * for the finding; declined wins over not a problem, as it keeps the finding
    * visible.
    */
  private[review] def decide(
      handed: List[IdentifiedFinding],
      reply: FixOutcome
  ): (List[Decision], List[FindingId]) =
    val claims: List[(FindingId, Verdict)] =
      reply.fixed.map(_ -> Verdict.Fixed) ++
        reply.declined.map(r => r.id -> Verdict.Declined(r.reason)) ++
        reply.notAProblem.map(r => r.id -> Verdict.NotAProblem(r.reason))
    val answers = Answers.resolve(handed, claims)
    val decisions =
      answers.answered.map(Decision(_, _)) ++
        answers.unanswered.map(Decision(_, Verdict.Unanswered))
    (decisions, answers.unknownIds)
