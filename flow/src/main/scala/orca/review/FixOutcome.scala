package orca.review

import orca.agents.Announce
import orca.json.{JsonData, given}
import orca.util.PromptResource

/** The fixer's reply for one fix turn. It should name every finding once, but
  * an agent can forget or miscopy an id, so read it only through
  * [[FixOutcome.decide]].
  */
private[review] case class FixOutcome(
    fixed: List[FindingId],
    declined: List[RefusedFinding],
    notAProblem: List[RefusedFinding]
) derives JsonData

private[review] object FixOutcome:
  /** Silent: the loop announces each fix turn itself ([[announceFixTurn]]). */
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
