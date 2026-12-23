package orca.review

import orca.InStage
import orca.agents.{Agent, AgentInput, Announce, PromptEvent}
import orca.effect.Host
import orca.json.{JsonData, given}
import orca.plan.Task
import orca.review.diff.{DiffCoverage, DiffText}
import orca.util.PromptResource

/** What the scope arbiter is handed: its instructions, the user's request, the
  * task under review, the change set as of now and how far back it reaches —
  * what tells a regression from a problem the code already had — the findings
  * already recorded as open or follow-ups, which a new one may repeat, those
  * rejected as not a problem, whose reasons a new one may dispute, and the
  * reviewers' new findings to triage.
  */
private[review] case class ScopeRequest(
    instructions: String,
    userRequest: String,
    task: Task,
    changeSet: DiffText,
    coverage: DiffCoverage,
    open: List[OpenFinding],
    notAProblem: List[RejectedFinding],
    findings: List[IdentifiedFinding]
)

private[review] object ScopeRequest:
  given AgentInput[ScopeRequest] with
    def serialize(r: ScopeRequest): String =
      val findings = r.findings
        .map(FixRequest.renderFinding)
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
        openBlock(r.open) +
        notAProblemBlock(r.notAProblem) +
        s"Findings to triage:\n$findings"

  /** The open findings by id, follow-ups apart, each part followed by a blank
    * line and left out when empty.
    */
  private def openBlock(all: List[OpenFinding]): String =
    val (followUps, open) = all.partition(_.reason.isFollowUp)
    List(
      "Follow-ups already in the backlog, by id, each with its reason:" ->
        followUps,
      ("Findings still open from earlier rounds, by id, each with the " +
        "reason recorded for it:") -> open
    ).collect:
      case (heading, entries) if entries.nonEmpty =>
        s"$heading\n${ReviewLoopPrompts.openFindingLines(entries)}\n\n"
    .mkString

  /** The rejected findings, followed by a blank line; empty when there are
    * none.
    */
  private def notAProblemBlock(notAProblem: List[RejectedFinding]): String =
    if notAProblem.isEmpty then ""
    else
      "Findings closed earlier, by id, each with its reason:\n" +
        s"${ReviewLoopPrompts.rejectedFindingLines(notAProblem)}\n\n"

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

/** The scope arbiter's ruling on one finding, with its reason. */
private[review] case class ScopeRuling(id: FindingId, reason: String)
    derives JsonData

/** The scope arbiter's reply: what it takes the project and its users to be,
  * then each finding it was asked about, under `followUp` (out of scope),
  * `fixNow` (handed to the fixer) or `drop` (closed as not a problem).
  */
private[review] case class ScopeRulings(
    /** Only logged. Asked for first so the rulings are made against it. */
    project: String,
    followUp: List[ScopeRuling],
    fixNow: List[ScopeRuling],
    drop: List[ScopeRuling]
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
      .replace("{{nameById}}", ReviewLoopPrompts.NameById)

/** How the scope arbiter triaged a round's new reviewer findings: those left
  * for the fixer; a decision — follow-up or not a problem — on each of the
  * others; the titles it gave no ruling on, which the fixer gets too; and the
  * ids it named that it was not asked about.
  */
private[review] case class ScopeVerdicts(
    fixNow: List[IdentifiedFinding],
    decisions: List[Decision],
    unruled: List[String],
    unknownIds: List[FindingId]
):
  /** The progress line announcing these verdicts. */
  def summary: String =
    val unruledPart =
      if unruled.isEmpty then ""
      else s"; gave no ruling on ${unruled.mkString(", ")}"
    val unknownPart =
      if unknownIds.isEmpty then ""
      else
        s"; named ${unknownIds.map(_.value).mkString(", ")}, which it was " +
          "not asked about"
    s"Scope arbiter: ${fixNow.size} to fix now, " +
      s"${decisions.count(_.isFollowUp)} follow-ups, " +
      s"${decisions.count(_.isNotAProblem)} not a problem" +
      unruledPart + unknownPart

private[review] object ScopeVerdicts:
  /** `rulings` matched back to `findings`. A finding ruled dropped is decided
    * as not a problem. One not ruled on goes to the fixer. A finding ruled
    * several ways takes the ruling that keeps it most visible — fix now, then
    * follow-up, then dropped — since a wrong follow-up leaves the user's
    * request unmet, and a wrong drop leaves no trace in the PR.
    */
  def resolve(
      findings: List[IdentifiedFinding],
      rulings: ScopeRulings
  ): ScopeVerdicts =
    // `None` leaves the finding to the fixer.
    val claims: List[(FindingId, Option[Verdict])] =
      rulings.fixNow.map(_.id -> None) ++
        rulings.followUp.map(r => r.id -> Some(Verdict.FollowUp(r.reason))) ++
        rulings.drop.map(r => r.id -> Some(Verdict.NotAProblem(r.reason)))
    val answers = Answers.resolve(findings, claims)
    val decisions = answers.answered.collect:
      case (finding, Some(verdict)) => Decision(finding, verdict)
    ScopeVerdicts(
      fixNow = findings.diff(decisions.map(_.finding)),
      decisions = decisions,
      unruled = answers.unanswered.map(_.finding.title.value),
      unknownIds = answers.unknownIds
    )

private[review] object ScopeArbiter:
  private val Name: String = "scope-arbiter"

  /** Ask `agent`, read-only, to triage each of `request`'s findings as fix now,
    * follow-up or dropped, and resolve its reply as [[ScopeVerdicts.resolve]]
    * says. The turn keeps `agent`'s own cost role (`planning` for the default
    * planning agent) and is named `scope-arbiter` in per-agent costs.
    */
  def rule(agent: Agent[?], request: ScopeRequest)(using
      InStage,
      Host
  ): ScopeVerdicts =
    ReviewLogging.scope(request)
    val rulings = agent.withReadOnly
      .withName(Name)
      .resultAs[ScopeRulings]
      .autonomous
      .run(request, PromptEvent.Suppress)
    ReviewLogging.scopeProject(rulings.project)
    ScopeVerdicts.resolve(request.findings, rulings)
