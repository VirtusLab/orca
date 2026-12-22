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
    recorded: List[OpenFinding],
    notAProblem: List[RejectedFinding],
    findings: List[IdentifiedFinding]
)

private[review] object ScopeRequest:
  given AgentInput[ScopeRequest] with
    def serialize(r: ScopeRequest): String =
      val findings = r.findings
        .map(f => FixRequest.renderFinding(f.keyed.key, f.finding))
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
        recordedBlock(r.recorded) +
        notAProblemBlock(r.notAProblem) +
        s"Findings to triage:\n$findings"

  /** The recorded findings by id, follow-ups apart, each part followed by a
    * blank line and left out when empty.
    */
  private def recordedBlock(recorded: List[OpenFinding]): String =
    val (followUps, open) = recorded.partition(_.reason.isFollowUp)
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
      "Findings closed earlier, each with its reason:\n" +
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

/** The scope arbiter's ruling on one finding, named by its key and title, with
  * its reason.
  */
private[review] case class ScopeRuling(title: Title, reason: String)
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
      .replace("{{echoByKey}}", ReviewLoopPrompts.EchoByKey)

/** How the scope arbiter triaged a round's new reviewer findings: the
  * follow-ups, each with the arbiter's reason; the findings it closed as not a
  * problem; the ids left for the fixer; the titles it gave no ruling on, which
  * the fixer gets too; and the rulings that named no finding it was asked
  * about.
  */
private[review] case class ScopeVerdicts(
    followUps: List[OpenFinding],
    dropped: List[RejectedFinding],
    fixNow: Set[FindingId],
    unruled: List[String],
    unresolvedEchoes: List[String]
):
  /** The progress line announcing these verdicts. */
  def summary: String =
    val unruledPart =
      if unruled.isEmpty then ""
      else s"; gave no ruling on ${unruled.mkString(", ")}"
    val unresolvedPart =
      if unresolvedEchoes.isEmpty then ""
      else
        s"; named ${unresolvedEchoes.mkString(", ")}, which matched no " +
          "finding it was asked about"
    s"Scope arbiter: ${fixNow.size} to fix now, ${followUps.size} " +
      s"follow-ups, ${dropped.size} not a problem$unruledPart$unresolvedPart"

private[review] object ScopeVerdicts:
  /** `rulings` matched back to `findings`. A finding ruled a follow-up is one,
    * and a finding ruled dropped is rejected as not a problem, each with the
    * arbiter's reason. Every other one goes to the fixer: ruled fix now, or not
    * ruled on. A finding ruled several ways takes the ruling that keeps it most
    * visible — fix now, then follow-up, then dropped — since a wrong follow-up
    * leaves the user's request unmet, and a wrong drop leaves no trace in the
    * PR. A drop must name one defect, since it closes the finding; one naming
    * several closes none.
    */
  def resolve(
      findings: List[IdentifiedFinding],
      rulings: ScopeRulings
  ): ScopeVerdicts =
    def echoes(rs: List[ScopeRuling]): List[(String, String)] =
      rs.map(r => (r.title.value, r.reason))
    val fixNow = FixOutcome.claim(
      findings,
      echoes(rulings.fixNow),
      Set.empty,
      identity
    )
    val followUp =
      FixOutcome.claim(findings, echoes(rulings.followUp), fixNow.ids, identity)
    val drop = FixOutcome.claim(
      findings,
      echoes(rulings.drop),
      fixNow.ids ++ followUp.ids,
      FixOutcome.oneDefect
    )
    val ruled = fixNow.ids ++ followUp.ids ++ drop.ids
    ScopeVerdicts(
      followUps = followUp.entries.map((h, reason) =>
        h.open(OpenReason.OutOfScope(reason))
      ),
      dropped = drop.entries.map((h, reason) =>
        RejectedFinding(h.finding.title, h.finding.location, reason)
      ),
      fixNow = findings.map(_.id).toSet -- followUp.ids -- drop.ids,
      unruled = findings
        .filterNot(h => ruled(h.id))
        .distinctBy(_.id)
        .map(_.finding.title.value),
      unresolvedEchoes =
        fixNow.unresolved ++ followUp.unresolved ++ drop.unresolved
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
