package orca.review

import orca.InStage
import orca.agents.{Agent, AgentInput, Announce, PromptEvent}
import orca.effect.Host
import orca.json.{JsonData, given}
import orca.plan.{Task, Title}
import orca.review.diff.{DiffCoverage, DiffText}
import orca.util.PromptResource

/** What the scope arbiter is handed: its instructions, the user's request, the
  * task under review, the change set as of now and how far back it reaches —
  * what tells a defect the run introduced from one it found — and the fixer's
  * out-of-scope proposals.
  */
private[review] case class ScopeRequest(
    instructions: String,
    userRequest: String,
    task: Task,
    changeSet: DiffText,
    coverage: DiffCoverage,
    proposals: List[OutOfScopeProposal]
)

private[review] object ScopeRequest:
  given AgentInput[ScopeRequest] with
    def serialize(r: ScopeRequest): String =
      val proposals = r.proposals
        .map(p =>
          FixRequest.renderFinding(p.finding.keyed.key, p.finding.finding) +
            s"\n    fixer's reason: ${oneLine(p.fixerReason)}"
        )
        .mkString("\n\n")
      // A flow with no planning stage passes the request as the task's title.
      val task =
        List(r.task.title.value, r.task.description)
          .flatMap(t =>
            ReviewLoopPrompts.addedText(text = t, shown = r.userRequest)
          ) match
          case Nil   => ""
          case lines =>
            "The task under review (what this run decided, not what the " +
              s"user asked for):\n${lines.mkString("\n")}\n\n"
      // No `stripMargin`: a reviewer's description or suggestion can carry
      // `|`-margin blocks, which it would eat.
      s"${r.instructions}\n\n${ScopeRulings.ReplyFormat}\n\n" +
        s"The user's request for this run:\n${r.userRequest}\n\n" + task +
        s"${changeSetHeading(r.coverage)}\n\n" +
        s"${ReviewLoopPrompts.diffBlock(r.changeSet)}\n\n" +
        s"Findings the fixer judged out of scope:\n$proposals"

  private def changeSetHeading(coverage: DiffCoverage): String =
    val latest = "committed or not, including the fixer's latest edits"
    coverage match
      case DiffCoverage.Since(start) =>
        s"Everything this run has changed since commit $start, $latest:"
      case DiffCoverage.Stage(_) =>
        s"Everything the current stage has changed, $latest. Earlier stages " +
          "of this run may have changed code this diff does not show:"
      case DiffCoverage.Fixed =>
        "The change set the reviewers were given. This run may have changed " +
          "code this diff does not show:"

/** The scope arbiter's ruling on one finding, named by its key and title, with
  * its reason.
  */
private[review] case class ScopeRuling(title: Title, reason: String)
    derives JsonData

/** The scope arbiter's reply: each finding it was asked about, under
  * `outOfScope` (a follow-up) or `inScope` (back to the fixer).
  */
private[review] case class ScopeRulings(
    outOfScope: List[ScopeRuling],
    inScope: List[ScopeRuling]
) derives JsonData

private[review] object ScopeRulings:
  /** Silent — the loop announces the arbiter's counts itself. */
  given Announce[ScopeRulings] = Announce.from(_ => "")

  /** How the arbiter must word its reply to be matched back. Sent after the
    * caller's instructions, which can be replaced.
    */
  val ReplyFormat: String =
    PromptResource
      .load("/orca/review/prompts/scope-reply.md")
      .replace("{{echoByKey}}", ReviewLoopPrompts.EchoByKey)

/** Why a finding the fixer proposed as out of scope goes back to it. */
private[review] enum SentBackReason:
  /** The scope arbiter ruled it within the user's request, in `text`. */
  case RuledInScope(text: String)

  /** The scope arbiter's reply named no ruling on it. */
  case NoRuling

  /** The reason as the fixer is told it, in its own terms. */
  def describe: String = this match
    case RuledInScope(text) => text
    case NoRuling           =>
      "the check against the user's request gave no answer for it, so it " +
        "counts as within the request"

/** A finding going back to the fixer after the scope arbiter, and why. */
private[review] case class SentBack(
    finding: IdentifiedFinding,
    why: SentBackReason
)

/** What the scope arbiter decided about a fix turn's out-of-scope proposals:
  * the follow-ups, each with the arbiter's reason; the findings sent back to
  * the fixer; and the rulings that named no finding it was asked about.
  */
private[review] case class ScopeVerdicts(
    followUps: List[OpenFinding],
    sentBack: List[SentBack],
    unresolvedEchoes: List[String]
):
  /** The progress line announcing these verdicts. */
  def summary: String =
    val unruled = sentBack.collect:
      case SentBack(f, SentBackReason.NoRuling) => f.finding.title.value
    val unruledPart =
      if unruled.isEmpty then ""
      else s"; gave no ruling on ${unruled.mkString(", ")}"
    val unresolvedPart =
      if unresolvedEchoes.isEmpty then ""
      else
        s"; named ${unresolvedEchoes.mkString(", ")}, which matched no " +
          "finding it was asked about"
    s"Scope arbiter: ${followUps.size} kept out of scope, " +
      s"${sentBack.size} sent back to the fixer$unruledPart$unresolvedPart"

private[review] object ScopeVerdicts:
  /** `rulings` matched back to the findings of `proposals`. A finding ruled out
    * of scope is a follow-up with the arbiter's reason. Every other one goes
    * back to the fixer: ruled in scope — also when it is ruled both ways, since
    * a wrong follow-up leaves the user's request unmet — or not ruled on, as
    * the fixer's call was not checked.
    */
  def resolve(
      proposals: List[OutOfScopeProposal],
      rulings: ScopeRulings
  ): ScopeVerdicts =
    val asked = proposals.map(_.finding)
    def matched(
        rs: List[ScopeRuling]
    ): List[(ScopeRuling, List[IdentifiedFinding])] =
      rs.map(r => r -> FixOutcome.matchEcho(asked, r.title.value))
    val inScope = matched(rulings.inScope)
    val outOfScope = matched(rulings.outOfScope)
    val inScopeIds = inScope.flatMap(_._2.map(_.id)).toSet
    val followUps = outOfScope
      .flatMap((r, hs) =>
        hs.filterNot(h => inScopeIds(h.id))
          .map(_.open(OpenReason.OutOfScope(r.reason)))
      )
      .distinctBy(_.id)
    val ruled = inScopeIds ++ followUps.map(_.id)
    ScopeVerdicts(
      followUps = followUps,
      sentBack = inScope
        .flatMap((r, hs) =>
          hs.map(SentBack(_, SentBackReason.RuledInScope(r.reason)))
        )
        .distinctBy(_.finding.id) ++
        asked
          .filterNot(h => ruled(h.id))
          .map(SentBack(_, SentBackReason.NoRuling)),
      unresolvedEchoes = (inScope ++ outOfScope).collect:
        case (r, Nil) => r.title.value
    )

private[review] object ScopeArbiter:
  private val Name: String = "scope-arbiter"

  /** Ask `agent`, read-only, whether each of `request`'s proposals is out of
    * the user's request, and resolve its reply as [[ScopeVerdicts.resolve]]
    * says.
    */
  def rule(agent: Agent[?], request: ScopeRequest)(using
      InStage,
      Host
  ): ScopeVerdicts =
    ReviewLogging.scope(request)
    val rulings = agent.withReadOnly
      .withName(Name)
      .withRole(ReviewerPrompts.Role)
      .resultAs[ScopeRulings]
      .autonomous
      .run(request, PromptEvent.Suppress)
    ScopeVerdicts.resolve(request.proposals, rulings)
