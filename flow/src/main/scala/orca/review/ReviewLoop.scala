package orca.review

import orca.{FlowContext, FlowControl, InStage, WorkspaceWrite}
import orca.agents.PromptEvent
import orca.effect.{Host, Processes}
import orca.events.OrcaEvent

/** The loop behind [[reviewAndFixLoop]] and [[reviewThenFix]], one instance per
  * call. What one round leaves for the next is passed along, never kept in a
  * field: the findings in [[RecordedFindings]], the agents' history and
  * conversations in [[ReviewerState]].
  */
private[review] class ReviewFixLoop(
    config: ReviewLoopConfig
)(using
    ctx: FlowContext,
    ev: InStage
):
  import config.*

  private val roster: List[RosterEntry] = RosterEntry.roster(reviewers)

  private val reviewRound = new ReviewRound(
    lintGate,
    checks,
    diffSource,
    ReviewFraming(task, userRequest, diffSource.coverage),
    findingCounter
  )

  /** Run review rounds and fix turns as `shape` says, starting from the
    * findings in `prior`, and return what is left on record.
    */
  def run(
      shape: LoopShape,
      prior: RecordedFindings
  )(using fc: FlowControl, ws: WorkspaceWrite, host: Host): ReviewOutcome =
    // A progress marker, not a committing stage: the enclosing implement-task
    // stage already names the work and owns the commit (ADR 0018 §2.2).
    orca.display("Review & fix")
    val pick: List[ReviewBatch] -> List[RosterEntry] = prepareSelection()
    // Here and after each fix turn, so every round reads a formatted tree and
    // the enclosing stage commits one.
    formatWorkspace()

    @scala.annotation.tailrec
    def loop(
        round: Int,
        recorded: RecordedFindings,
        reviewers: ReviewerState
    ): ReviewOutcome =
      announceRound(shape, round)
      // The gates run every round, so what they reported before is dropped.
      val known = recorded.withoutGates(reviewRound.gates)
      val active = activeReviewers(shape, round, pick, reviewers.history)
      val report = reviewRound.run(active, known, reviewers)
      // A follow-up is final.
      val findings = withoutFollowUps(report.findings, known)

      if findings.isEmpty then exit(Exit.Clean(round), shape, known)
      // Round N follows N - 1 fix turns.
      else if round > shape.maxFixTurns then
        val reason = OpenReason.CapReached(shape.maxFixTurns)
        exit(Exit.Cap, shape, known.leaveOpen(findings, reason))
      else
        // The arbiter rules on new reviewer findings: fix now, follow-up, or
        // not a problem.
        val triaged = triage(findings, known)
        // The fixer fixes, declines or rejects the rest.
        val (fixerDecisions, unknownIds) = fix(triaged.fixNow)
        formatWorkspace()
        val decisions = triaged.decisions ++ fixerDecisions
        val settled = known.settle(decisions)
        val reviewersAllowedNext = shape.reviewersRunIn(round + 1)
        // Again when the code changed, or to show reviewers a rejection.
        val again = fixerDecisions.exists(_.isFix) ||
          (reviewersAllowedNext &&
            fixerDecisions.exists(_.rejectsReviewerFinding))
        announceFixTurn(
          decisions,
          unknownIds,
          reviewersRunNext = again && reviewersAllowedNext
        )
        if again then loop(round + 1, settled, report.reviewers)
        else
          val nothingHanded = triaged.fixNow.isEmpty
          exit(Exit.Halted(nothingHanded), shape, settled)

    loop(round = 1, prior, ReviewerState.empty)

  /** The reviewers `select` picks for `round`; none when `shape` runs no
    * reviewers in it.
    */
  private def activeReviewers(
      shape: LoopShape,
      round: Int,
      select: List[ReviewBatch] -> List[RosterEntry],
      history: List[ReviewBatch]
  ): List[RosterEntry] =
    if !shape.reviewersRunIn(round) then Nil
    else
      val active = select(history).distinctBy(_.id)
      // Without lint and check findings the loop then ends, which would look
      // like a clean review.
      if active.isEmpty && roster.nonEmpty then
        ctx.emit(
          OrcaEvent.Step("reviewer selection returned no reviewers this round")
        )
      active

  /** `findings` split by the scope arbiter. Only a reviewer's finding that
    * isn't open in `known` is triaged; the rest go to the fixer.
    */
  private def triage(
      findings: List[IdentifiedFinding],
      known: RecordedFindings
  )(using
      fc: FlowControl,
      host: Host
  ): Triaged =
    val openIds = known.open.map(_.id).toSet
    val candidates =
      findings.filterNot(f => openIds(f.id) || f.gate.isDefined)
    if candidates.isEmpty then Triaged(findings, Nil)
    else
      // A stage-scoped diff misses what earlier stages wrote, which tells a
      // regression, or a flaw the run wrote, from a problem the code already
      // had.
      val changes = ReviewDiff.widenedToRun(diffSource)
      val verdicts = ScopeArbiter.rule(
        agent = scopeArbiter.getOrElse(ctx.planningAgent),
        request = ScopeRequest(
          instructions = scopeInstructions,
          userRequest = userRequest,
          task = task,
          changeSet = changes.sample().text,
          coverage = changes.coverage,
          open = known.open,
          notAProblem = known.notAProblem,
          findings = candidates
        )
      )
      orca.display(verdicts.summary)
      Triaged(
        fixNow = findings.diff(verdicts.decisions.map(_.finding)),
        decisions = verdicts.decisions
      )

  /** Hand `findings` to the coder, if there are any, and return a decision on
    * each, plus the ids it named that it was not handed.
    */
  private def fix(findings: List[IdentifiedFinding])(using
      fc: FlowControl,
      ws: WorkspaceWrite,
      host: Host
  ): (List[Decision], List[FindingId]) =
    if findings.isEmpty then (Nil, Nil)
    else
      val request =
        FixRequest(instructions = fixInstructions, findings = findings)
      ReviewLogging.fix(request)
      val reply =
        coderSession.resultAs[FixOutcome].run(request, PromptEvent.Suppress)
      FixOutcome.decide(findings, reply)

  /** End the loop: announce why, then what `recorded` holds, and return it.
    * Printed here because a run's callers usually discard the
    * [[ReviewOutcome]]; not in earlier rounds, as a later one may still fix a
    * declined finding.
    */
  private def exit(
      exit: Exit,
      shape: LoopShape,
      recorded: RecordedFindings
  ): ReviewOutcome =
    val headline = (exit, shape) match
      case (Exit.Clean(round), LoopShape.SinglePass) if round > 1 =>
        SinglePassMessage
      case (Exit.Clean(round), _) => cleanExitMessage(recorded.open, round)
      case (Exit.Cap, LoopShape.Converge(max)) => capExitMessage(max)
      case (Exit.Cap, LoopShape.SinglePass)    => SinglePassMessage
      case (Exit.Halted(nothingHanded), _)     =>
        if nothingHanded then AllTriagedMessage else FixerHaltMessage
    shape match
      case LoopShape.SinglePass  => warnOfFailingGates(recorded.open)
      case LoopShape.Converge(_) => ()
    orca.display(headline)
    formatOpenFindings(recorded.open, recorded.notAProblem)
      .foreach(orca.display)
    ReviewOutcome(
      recorded.open,
      skipped = None,
      notAProblem = recorded.notAProblem
    )

  /** Run the selector's one-time effects, such as the picker's LLM call, and
    * return its pure choice for each round.
    */
  private def prepareSelection()(using
      Host
  ): List[ReviewBatch] -> List[RosterEntry] =
    reviewerSelection.prepare(roster, task.title, diffSource.sample().paths)

  /** Run the format commands in order. A nonzero exit is reported, and stops
    * neither the commands after it nor the review. ADR 0024 says why formatting
    * is a step of the loop.
    */
  private def formatWorkspace()(using
      ws: WorkspaceWrite,
      procs: Processes
  ): Unit =
    ws.check("reviewFixLoop.formatWorkspace")
    formatCommands.foreach: cmd =>
      val exitCode = runShell(cmd).exitCode
      if exitCode != 0 then
        ctx.emit(
          OrcaEvent.Step(s"format command failed (exit $exitCode): $cmd")
        )

  /** Number the round, unless `shape` is a single pass: its later rounds only
    * run the gates.
    */
  private def announceRound(shape: LoopShape, round: Int): Unit =
    shape match
      case LoopShape.Converge(_) => orca.display(s"Round $round")
      case LoopShape.SinglePass  => ()

  /** `findings` without re-reports of the follow-ups in `known`, naming those
    * it leaves out on screen.
    */
  private def withoutFollowUps(
      findings: List[IdentifiedFinding],
      known: RecordedFindings
  ): List[IdentifiedFinding] =
    val followUps = known.open.filter(_.reason.isFollowUp).map(_.id).toSet
    val (dropped, kept) = findings.partition(f => followUps(f.id))
    if dropped.nonEmpty then
      orca.display(
        "Not sent to the fixer, already a follow-up: " +
          dropped.map(_.finding.title.value).mkString(", ")
      )
    kept

/** When a review stops: after a round that finds nothing for the fixer, after
  * one that still finds something once `maxFixTurns` are used up, or after a
  * fix turn that gives no reason for another round. A reason is a fix, or a
  * rejected reviewer's finding when `reviewersRunIn` the next round, so they
  * can dispute it.
  */
private[review] enum LoopShape:
  /** Reviewers in every round, at most `max` fix turns. */
  case Converge(max: Int)

  /** Reviewers in the first round only: their findings get one fix turn, whose
    * fixes go unreviewed. The second fix turn is for the gates.
    */
  case SinglePass

  def maxFixTurns: Int = this match
    case Converge(max) => max
    case SinglePass    => 2

  def reviewersRunIn(round: Int): Boolean = this match
    case Converge(_) => true
    case SinglePass  => round == 1

/** Why the loop ended. */
private enum Exit:
  /** Round `round` found nothing for the fixer. */
  case Clean(round: Int)

  /** A round found something with all fix turns used up. */
  case Cap

  /** A fix turn gave no reason for another round. `nothingHanded`: the arbiter
    * triaged every finding, so the fixer was handed none.
    */
  case Halted(nothingHanded: Boolean)

/** A round's findings after the scope arbiter's triage: those the fixer is
  * handed, and what the arbiter decided about the others.
  */
private case class Triaged(
    fixNow: List[IdentifiedFinding],
    decisions: List[Decision]
)
