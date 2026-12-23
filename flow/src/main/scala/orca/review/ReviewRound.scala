package orca.review

// Separation checked (imports below) so the reviewer fan-out may capture the
// shared `InStage`, while an exclusive `FlowControl`/`WorkspaceWrite` capture
// is a compile error where the thunks are typed `() => AgentOutcome` (ADR 0018
// §6, pinned by `orca.CcNegativeCompileTest`).
import language.experimental.captureChecking
import language.experimental.separationChecking

import orca.{FlowContext, InStage}
import orca.concurrency.mapParUnordered
import orca.effect.{Host, Random}
import orca.events.OrcaEvent
import orca.review.diff.{DiffSample, ReviewDiffSource}
import orca.runlog.FindingCounter
import orca.util.TextUtil

/** How many of a round's agent turns run at once, the lint gate's included.
  * Fixed because each is an agent subprocess, and a project can add any number
  * of reviewers in `.orca/reviewers/` (ADR 0023).
  */
private[review] val MaxConcurrentReviewTasks: Int = 8

/** One review round, run as often as the loop asks: the checks, then the
  * reviewers in parallel with the lint gate.
  */
private[review] class ReviewRound(
    lintGate: Option[Lint],
    checks: List[ReviewCheck],
    diffSource: ReviewDiffSource,
    framing: ReviewFraming,
    findingCounter: FindingCounter
)(using
    ctx: FlowContext,
    ev: InStage
):
  /** The gates every round runs. */
  val gates: Set[GateSource] =
    lintGate.map(_ => GateSource.Lint).toSet ++
      checks.map(c => GateSource.Check(c.name))

  // Displayed for the lint gate's own findings, and the identity its LLM runs
  // are tagged with.
  private val lintName: String = GateSource.Lint.describe

  /** Run the round with the `active` reviewers, continuing from `reviewers`.
    *
    * Each reviewer is shown all of `known`, not just what the last round added:
    * it may be running for the first time. None is told what was fixed, as that
    * is for it to check.
    */
  def run(
      active: List[RosterEntry],
      known: RecordedFindings,
      reviewers: ReviewerState
  )(using Host): RoundReport =
    // Before the fan-out, so a check timing or building the code doesn't compete
    // with lint and the reviewers.
    val checkFindings = runChecks(known)
    val agentNames =
      active.map(_.name.value) ++ Option.when(lintGate.isDefined)(lintName)
    if agentNames.nonEmpty then
      ctx.emit(
        OrcaEvent.Step(
          s"Running ${TextUtil.pluralize(agentNames.size, "review agent")}: " +
            agentNames.mkString(", ")
        )
      )
    val outcomes = runReviewersAndLint(active, known, reviewers)
    collectRound(active, reviewers, outcomes, checkFindings)

  /** Run the checks in order, emitting one Step per check as it finishes. */
  private def runChecks(known: RecordedFindings)(using
      Host
  ): List[IdentifiedFinding] =
    if checks.nonEmpty then
      ctx.emit(
        OrcaEvent.Step(s"Running checks: ${checks.map(_.name).mkString(", ")}")
      )
    checks.flatMap: check =>
      val findings =
        reported(
          Some(GateSource.Check(check.name)),
          known,
          check.evaluate().findings
        )
      ctx.emit(OrcaEvent.Step(formatReviewerOutcome(check.name, findings)))
      findings

  /** What one fork of the round's fan-out came back with. */
  private enum AgentOutcome:
    case Reviewer(contribution: RoundContribution)
    case Lint(contribution: LintContribution)

  /** Run every active reviewer and the lint gate concurrently, emitting one
    * Step per agent as it finishes. The outcomes are in completion order.
    */
  private def runReviewersAndLint(
      active: List[RosterEntry],
      known: RecordedFindings,
      reviewers: ReviewerState
  )(using Host): List[AgentOutcome] =
    // Sampled once, so every reviewer in the round sees the same change set.
    // Every round, because a resumed reviewer left to find it alone runs
    // `git diff HEAD`, which is empty as soon as the fixer commits.
    val current =
      if active.isEmpty then DiffSample.empty else diffSource.sample()

    // Only labels the prompts in the trace.
    val round = reviewers.history.size + 1

    val reviewerTasks: List[() => AgentOutcome] =
      active.map: e =>
        val stored = reviewers.sessions.get(e.id)
        () =>
          val (result, session) =
            ReviewerTurn.run(
              e,
              stored,
              current,
              framing,
              known.open,
              known.notAProblem,
              round
            )
          AgentOutcome.Reviewer(
            RoundContribution(
              e,
              reported(gate = None, known, result.findings),
              session
            )
          )

    val lintRound: Option[LintRound] = lintGate.map: gate =>
      LintRound(gate, reviewers.lintChat.getOrElse(lintSummariser(gate)))

    val lintTaskOpt: Option[() => AgentOutcome] =
      lintRound.map: r =>
        () =>
          val report =
            lint(r.gate.commands, r.summariser, ReviewLoopPrompts.SummariseLint)
          AgentOutcome.Lint(
            LintContribution(
              reported(
                Some(GateSource.Lint),
                known,
                report.result.findings
              ),
              report.resumableSummariser
            )
          )

    // Lint goes first because `mapParUnordered` draws in order: at the cap the
    // gate would otherwise wait for a reviewer to finish.
    val tasks = lintTaskOpt.toList ++ reviewerTasks
    if tasks.isEmpty then Nil
    else
      mapParUnordered(tasks.size.min(MaxConcurrentReviewTasks))(tasks)(
        _.apply()
      ):
        case AgentOutcome.Reviewer(c) =>
          ctx.emit(
            OrcaEvent.Step(
              formatReviewerOutcome(c.entry.name.value, c.findings)
            )
          )
        case AgentOutcome.Lint(c) =>
          ctx.emit(
            OrcaEvent.Step(formatReviewerOutcome(lintName, c.findings))
          )

  /** Fold the round's `outcomes` and what the checks found into its report.
    * Reviewers are put back in `active` order, so that nothing downstream
    * depends on which finished first.
    */
  private def collectRound(
      active: List[RosterEntry],
      reviewers: ReviewerState,
      outcomes: List[AgentOutcome],
      checkFindings: List[IdentifiedFinding]
  ): RoundReport =
    val byId = outcomes.collect { case AgentOutcome.Reviewer(c) =>
      c.entry.id -> c
    }.toMap
    val contributions = active.flatMap(e => byId.get(e.id))
    val lint = outcomes.collectFirst { case AgentOutcome.Lint(c) => c }
    RoundReport(
      findings = IdentifiedFinding.mergeById(
        contributions.flatMap(_.findings) ++
          lint.toList.flatMap(_.findings) ++
          checkFindings
      ),
      // A round that ran no agent adds nothing to the history the selector
      // reads.
      reviewers =
        if outcomes.isEmpty then reviewers
        else
          reviewers.afterRound(
            contributions,
            lint.flatMap(_.resumableSummariser)
          )
    )

  /** A fresh conversation for the lint gate's summary, billed under the
    * reviewers' cost role.
    */
  private def lintSummariser(gate: Lint)(using Random): Lint.Summariser =
    Lint.summariser(
      gate.agent.withName(lintName).withRole(ReviewerPrompts.Role)
    )

  private def reported(
      gate: Option[GateSource],
      recorded: RecordedFindings,
      findings: List[ReviewFinding]
  ): List[IdentifiedFinding] =
    IdentifiedFinding.reported(findingCounter, gate, recorded, findings)

/** What one review round found, in the order the fixer is handed it, one entry
  * per id, and the state to carry into the next round.
  */
private[review] case class RoundReport(
    findings: List[IdentifiedFinding],
    reviewers: ReviewerState
)

/** What each round passes to the next about its agents. `history` has the
  * latest round first; `sessions` holds each reviewer that has run at least
  * once; `lintChat` is the lint conversation, while it is safe to resume
  * ([[LintReport]]).
  */
private[review] case class ReviewerState(
    history: List[ReviewBatch],
    sessions: Map[ReviewerId, SessionEntry],
    lintChat: Option[Lint.Summariser]
):
  def afterRound(
      reviewers: List[RoundContribution],
      lintChat: Option[Lint.Summariser]
  ): ReviewerState =
    ReviewerState(
      history = ReviewBatch(
        reviewers.map(c => (c.entry, ReviewResult(c.findings.map(_.finding))))
      ) :: history,
      sessions = sessions ++ reviewers.map(c => c.entry.id -> c.session),
      lintChat = lintChat
    )

private[review] object ReviewerState:
  val empty: ReviewerState = ReviewerState(
    history = Nil,
    sessions = Map.empty,
    lintChat = None
  )

/** What one reviewer contributed to a round. */
private[review] case class RoundContribution(
    entry: RosterEntry,
    findings: List[IdentifiedFinding],
    session: SessionEntry
)

/** What the lint gate contributed to a round. */
private case class LintContribution(
    findings: List[IdentifiedFinding],
    resumableSummariser: Option[Lint.Summariser]
)

/** The lint gate this round, with the conversation its summary runs on. */
private case class LintRound(gate: Lint, summariser: Lint.Summariser)
