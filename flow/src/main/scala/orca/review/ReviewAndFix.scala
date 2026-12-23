package orca.review

import orca.{
  Configured,
  FlowContext,
  FlowControl,
  FlowSession,
  InStage,
  WorkspaceWrite
}
import orca.agents.Agent
import orca.effect.Host
import orca.events.OrcaEvent
import orca.plan.Task
import orca.review.diff.ReviewDiffSource
import orca.runlog.FindingCounter

/** Run `reviewers` in parallel over the changes, have the findings worth fixing
  * now fixed in `coderSession`, and review again. Ends when a round finds
  * nothing to fix, when a fix turn neither fixes anything nor rejects a
  * reviewer's finding as not a problem, or when a round still finds something
  * after `maxFixTurns`.
  *
  * Before each fix turn, `scopeArbiter` triages the reviewers' new findings,
  * and rejected ones reported again: fix now, follow-up, or not a problem — a
  * duplicate, wrong, or not worth a follow-up. The coder gets only the first
  * kind, plus open findings reported again and what the lint gate and the
  * checks reported. It answers each with fixed, declined (real, but not fixed
  * here) or not a problem.
  *
  * Later rounds' reviewers are shown which of their findings are open or
  * rejected, with the reasons, and can dispute one by reporting it again. Only
  * a follow-up is final.
  *
  * Returns, and prints, every finding still open with its reason: declined, a
  * follow-up, not mentioned by the coder, or still reported after the last fix
  * turn. A skipped review ([[ReviewOutcome.skipped]]) only returns those of
  * `priorReviews`. What the lint gate or a check reports replaces what it
  * reported before, so only its last run counts; its finding stays open when
  * the coder rejects it, as nothing has shown the failure gone. The reviewers'
  * findings rejected as not a problem are returned apart, in
  * [[ReviewOutcome.notAProblem]].
  */
def reviewAndFixLoop(
    /** Applies the fixes: `agent.session(name, seed)`. */
    coderSession: FlowSession,
    reviewers: List[ReviewerAgent[?]],
    /** The work under review: its title and description are shown to reviewers
      * apart from `userRequest`, so they can report a finding against what the
      * planner decided. A flow with no planning stage passes its prompt as the
      * title and an empty description.
      */
    task: Task,
    /** What the user asked for. Defaults to the run's prompt; a flow whose
      * prompt is only a pointer, such as an issue reference, passes the text it
      * points at. Shown to the reviewers and to the scope arbiter, which
      * triages against it.
      */
    userRequest: Option[String] = None,
    /** Run read-only. `None` uses the flow's `planningAgent`: triage is a scope
      * decision, and reviewers only report.
      */
    scopeArbiter: Option[Agent[?]] = None,
    /** Which reviewers run each round. The default drops a reviewer that
      * reported nothing in the last round, so it won't see later fixes.
      */
    reviewerSelection: ReviewerSelector = ReviewerSelector.default,
    /** Shell commands run in order, via `bash -c` in `ctx.workDir`, before the
      * first round and after each fix turn. A nonzero exit is reported but
      * doesn't stop the review. The default is the project's
      * `ctx.stackSettings.format` (ADR 0019).
      */
    formatCommands: Configured[List[String]] = Configured.FromSettings,
    /** The lint gate, run alongside the reviewers each round. The default runs
      * the project's `ctx.stackSettings.lint`, if any, summarised by
      * `reviewAgent.cheap`.
      */
    lint: Configured[Lint] = Configured.FromSettings,
    checks: List[ReviewCheck] = Nil,
    /** Counts fix turns, not rounds: one more round checks the last. */
    maxFixTurns: Int = DefaultMaxFixTurns,
    fixInstructions: String = ReviewLoopPrompts.Fix,
    scopeInstructions: String = ReviewLoopPrompts.Scope,
    /** Which change set the reviewers see. */
    diff: ReviewDiff = ReviewDiff.SampleFromStage,
    /** What earlier reviews returned, usually per-task [[reviewThenFix]] calls.
      * Reviewers are shown their open and rejected findings from round one, and
      * those not fixed since are returned with this loop's own. Open findings
      * of a gate this loop runs are left out, since the gate reports afresh.
      * Ones with the same title, location and gate become one.
      */
    priorReviews: List[ReviewOutcome] = Nil
)(using
    ctx: FlowContext,
    ev: InStage,
    fc: FlowControl,
    ws: WorkspaceWrite,
    host: Host
): ReviewOutcome =
  val prior = RecordedFindings.seeds(fc.findingCounter, priorReviews)
  ReviewDiff.resolve(diff) match
    case Left(skipped @ SkippedReview.NoStartingCommit) =>
      ctx.emit(
        OrcaEvent.Step(
          "skipping this review: the run has no usable starting commit to " +
            "diff the whole run against — its progress log records none, or " +
            "the one it records no longer sits behind HEAD (a rebase, or a " +
            "fresh clone). Start a fresh run if you need this review"
        )
      )
      // The seeds stay in: nothing after this loop reports them.
      ReviewOutcome(
        prior.open,
        skipped = Some(skipped),
        notAProblem = prior.notAProblem
      )
    case Right(source) =>
      new ReviewFixLoop(
        ReviewLoopConfig(
          coderSession = coderSession,
          reviewers = reviewers,
          reviewerSelection = reviewerSelection,
          task = task,
          userRequest = userRequest.getOrElse(ctx.userPrompt),
          formatCommands = resolveFormat(ctx, formatCommands),
          lintGate = resolveLint(ctx, lint),
          checks = checks,
          fixInstructions = fixInstructions,
          scopeArbiter = scopeArbiter,
          scopeInstructions = scopeInstructions,
          diffSource = source,
          findingCounter = fc.findingCounter
        )
      ).run(LoopShape.Converge(maxFixTurns), prior)

/** [[reviewAndFixLoop]] over the enclosing stage's changes, with reviewers in
  * the first round only and at most two fix turns. After a fix turn that fixed
  * something, just the lint gate and the checks run again; the second fix turn
  * is for what they report. A fix turn that fixes nothing ends the review,
  * without running the gates again. A warning names those that still fail at
  * the end.
  *
  * Nothing checks the fixer's word on the reviewers' findings, so use this
  * where a later stage reviews the same code again, such as a whole-run final
  * [[reviewAndFixLoop]] (ADR 0022 §2).
  *
  * Reviewers are picked by [[ReviewerSelector.agentDriven]]; the parameters and
  * the result mean what they do in [[reviewAndFixLoop]].
  */
def reviewThenFix(
    coderSession: FlowSession,
    reviewers: List[ReviewerAgent[?]],
    task: Task,
    userRequest: Option[String] = None,
    scopeArbiter: Option[Agent[?]] = None,
    formatCommands: Configured[List[String]] = Configured.FromSettings,
    lint: Configured[Lint] = Configured.FromSettings,
    checks: List[ReviewCheck] = Nil
)(using
    ctx: FlowContext,
    ev: InStage,
    fc: FlowControl,
    ws: WorkspaceWrite,
    host: Host
): ReviewOutcome =
  new ReviewFixLoop(
    ReviewLoopConfig(
      coderSession = coderSession,
      reviewers = reviewers,
      reviewerSelection = ReviewerSelector.agentDriven,
      task = task,
      userRequest = userRequest.getOrElse(ctx.userPrompt),
      formatCommands = resolveFormat(ctx, formatCommands),
      lintGate = resolveLint(ctx, lint),
      checks = checks,
      fixInstructions = ReviewLoopPrompts.Fix,
      scopeArbiter = scopeArbiter,
      scopeInstructions = ReviewLoopPrompts.Scope,
      diffSource = ReviewDiffSource.stage(ctx.git, fc.stageBaseCommit),
      findingCounter = fc.findingCounter
    )
  ).run(LoopShape.SinglePass, RecordedFindings.empty)

/** [[reviewAndFixLoop]]'s default `maxFixTurns`. Public because a test compares
  * the number the shipped flows state with it.
  */
val DefaultMaxFixTurns: Int = 3

private def resolveFormat(
    ctx: FlowContext,
    formatCommands: Configured[List[String]]
): List[String] =
  formatCommands match
    case Configured.FromSettings => ctx.stackSettings.format
    case Configured.Off          => Nil
    case Configured.Use(cs)      => cs

/** The lint gate to run, if any. Empty settings mean none, and then
  * `ctx.reviewAgent` isn't resolved.
  */
private def resolveLint(
    ctx: FlowContext,
    lint: Configured[Lint]
): Option[Lint] =
  lint match
    case Configured.FromSettings =>
      Option.when(ctx.stackSettings.lint.nonEmpty)(
        Lint(ctx.stackSettings.lint, ctx.reviewAgent.cheap)
      )
    case Configured.Off    => None
    case Configured.Use(l) => Some(l)

/** What both entry points hand [[ReviewFixLoop]]: their parameters, with the
  * defaults resolved.
  */
private[review] case class ReviewLoopConfig(
    coderSession: FlowSession,
    reviewers: List[ReviewerAgent[?]],
    reviewerSelection: ReviewerSelector,
    task: Task,
    userRequest: String,
    formatCommands: List[String],
    lintGate: Option[Lint],
    checks: List[ReviewCheck],
    fixInstructions: String,
    scopeArbiter: Option[Agent[?]],
    scopeInstructions: String,
    diffSource: ReviewDiffSource,
    findingCounter: FindingCounter
)
