package orca.review

// Separation checked (imports below) so the reviewer fan-out may capture the
// shared `InStage`, while an exclusive `FlowControl`/`WorkspaceWrite` capture
// is a compile error where the thunks are typed `() => AgentOutcome` (ADR 0018
// §6, pinned by `orca.CcNegativeCompileTest`). That is why `fc`/`ws` are
// method parameters rather than fields throughout this file.
import orca.effect.{Host, Processes, Random}
import language.experimental.captureChecking
import language.experimental.separationChecking

import orca.{
  Configured,
  FlowContext,
  FlowControl,
  FlowSession,
  InStage,
  WorkspaceWrite
}
import orca.concurrency.mapParUnordered
import orca.plan.Task
import orca.review.diff.{DiffSample, ReviewDiffSource}

import orca.agents.{Agent, PromptEvent}
import orca.events.OrcaEvent

import orca.util.TextUtil

/** How many of a round's agent turns run at once — the selected reviewers plus
  * the lint gate, which shares the budget. Each is an agent subprocess, so the
  * width is capped independently of the roster, which a project extends by
  * dropping files in `.orca/reviewers/` (ADR 0023). The gate is queued first,
  * so sharing the budget never postpones it.
  */
private[review] val MaxConcurrentReviewTasks: Int = 8

/** How many fix turns [[reviewAndFixLoop]] allows before giving up. Public
  * because the shipped flows pass the number at their call sites instead of
  * inheriting it, and a test checks those numbers against this one.
  */
val DefaultMaxFixTurns: Int = 3

/** How [[ReviewFixLoop.drive]] runs its rounds. */
private[review] enum LoopShape:
  /** Review, fix, and review again until a round is clean, the fixer neither
    * fixes anything nor rejects a reviewer's finding as not a problem (the
    * arbiter's closures don't count), or `maxFixTurns` fix turns have run — up
    * to `maxFixTurns + 1` rounds, since it counts fix turns, not rounds.
    */
  case Converge(maxFixTurns: Int)

  /** One review and at most one fix turn, whose fixes go unreviewed. */
  case SinglePass

  /** What follows a fix turn with `outcome`. `reviewerReported` holds the ids
    * of the turn's findings that a reviewer reported, as opposed to only the
    * lint gate or a check: rejecting one of those as not a problem is worth
    * another round, so the reviewers see the rejection. A gate's rejection is
    * not — lint is summarised afresh every round, and a check repeats its
    * failure on unchanged code, so either would report it again.
    */
  def afterFix(
      outcome: ReconciledFixOutcome,
      reviewerReported: Set[FindingId]
  ): AfterFixTurn = this match
    case Converge(_) if outcome.fixed.nonEmpty => AfterFixTurn.ReviewFixes
    case Converge(_)
        if outcome.notAProblem.exists(r => reviewerReported(r.finding.id)) =>
      AfterFixTurn.ReviewRejections
    case SinglePass if outcome.fixed.nonEmpty => AfterFixTurn.Stop
    case _                                    => AfterFixTurn.Halt

/** The headline shown when a loop gives up at the cap. */
private[review] def capExitMessage(maxFixTurns: Int): String =
  s"Reached max fix turns ($maxFixTurns)"

/** The headline for a round that found nothing for the fixer. Only the run's
  * first round can claim the review came back clean: a later round reaches here
  * after earlier rounds put findings on the screen, whether or not any are
  * still open. The block underneath ([[formatOpenFindings]]) counts and names
  * whatever is.
  */
private[review] def cleanExitMessage(
    open: List[OpenFinding],
    round: Int
): String =
  if round == 1 && open.isEmpty then "No findings"
  else "No new findings"

/** The headline shown when a loop stops because the fixer fixed nothing and
  * rejected no reviewer's finding as not a problem.
  */
private[review] val FixerHaltMessage: String =
  "Fixer reported no fixes; ending review"

/** The headline shown when a loop stops because the scope arbiter triaged every
  * finding the fixer would have been handed as a follow-up or not a problem.
  */
private[review] val AllTriagedMessage: String =
  "Every new finding is a follow-up or not a problem; ending review"

/** The headline for a single pass ([[reviewThenFix]]) that ended after its fix
  * turn, so that what was fixed goes unreviewed.
  */
private[review] val SinglePassMessage: String =
  "Fixes applied; not reviewing again"

/** End a loop: announce `headline`, then the closing block naming everything
  * `open` still holds and why, and what was rejected as not a problem
  * ([[formatOpenFindings]]), and return both as the loop's result.
  *
  * Every exit of the loop ends here, because the returned [[OpenFindings]] is
  * the one thing a run's callers discard — without this the record would exist
  * only in a value nobody reads. Intermediate rounds deliberately don't print
  * it: a finding declined in round one may well be fixed in round two.
  *
  * A loop that reaches an exit ran its review, so nothing was skipped.
  */
private def exitWith(
    headline: String,
    open: List[OpenFinding],
    notAProblem: List[RejectedFinding]
)(using FlowContext): OpenFindings =
  orca.display(headline)
  formatOpenFindings(open, notAProblem).foreach(orca.display)
  OpenFindings(open, skipped = None, notAProblem = notAProblem)

/** `existing` with `additions` merged in, keyed by [[FindingId]]: an id
  * `existing` already carries is refreshed with the latest entry in place, a
  * new one is appended, and duplicate ids within `additions` collapse to the
  * last. An entry is refreshed as [[refreshedEntry]] says.
  *
  * Every accumulation point in the loop goes through this, so a finding
  * declined in round one and re-declined — or later reported unaccounted for —
  * comes back as one entry saying the last thing known about it, never as two
  * entries with contradictory reasons.
  */
private[review] def recordOpen(
    existing: List[OpenFinding],
    additions: List[OpenFinding]
): List[OpenFinding] =
  val latest = additions.map(f => f.id -> f).toMap
  val existingIds = existing.map(_.id).toSet
  val refreshed =
    existing.map(f =>
      latest.get(f.id).fold(f)(l => refreshedEntry(earlier = f, latest = l))
    )
  val added =
    additions.map(_.id).distinct.filterNot(existingIds.contains).map(latest)
  refreshed ++ added

/** `earlier` updated by `latest`, a later record of the same finding: `latest`,
  * except that a follow-up ([[OpenReason.OutOfScope]]) keeps its reason, as it
  * is final.
  */
private[review] def refreshedEntry(
    earlier: OpenFinding,
    latest: OpenFinding
): OpenFinding =
  if earlier.reason.isFollowUp then latest.copy(reason = earlier.reason)
  else latest

/** `accumulated` with the findings the fixer resolved — fixed or rejected as
  * not a problem ([[ReconciledFixOutcome.resolved]]) — dropped, then
  * `additions` folded in ([[recordOpen]]).
  *
  * The loop prunes here, after every fix turn, because this is the one point a
  * fix verdict is observed: an entry left in past it reports a resolved finding
  * as still open, and — since the carried set is also what the next round's
  * reviewers are shown — shows it to them too.
  *
  * The trade-off: a fixer that falsely claims a fix drops the entry from the
  * record unless a reviewer reports the finding again. That re-report is the
  * same recovery the continue path already relies on for `unaccounted` findings
  * ([[ReconciledFixOutcome]]).
  */
private[review] def updateOpenFindings(
    accumulated: List[OpenFinding],
    resolvedIds: Set[FindingId],
    additions: List[OpenFinding]
): List[OpenFinding] =
  recordOpen(
    existing = accumulated.filterNot(f => resolvedIds.contains(f.id)),
    additions = additions
  )

/** What happens after a fix turn ([[LoopShape.afterFix]]). The announcement
  * ([[announceFixTurn]]) must not misreport it.
  */
private[review] enum AfterFixTurn:
  /** A loop reviews the fixes. */
  case ReviewFixes

  /** Nothing was fixed, but the fixer rejected a reviewer's finding: a loop
    * reviews again so the reviewers see the rejection.
    */
  case ReviewRejections

  /** A single pass ([[reviewThenFix]]) takes the fixes on trust and stops. */
  case Stop

  /** The fix turn gave no reason to review again. The round driver
    * ([[ReviewFixLoop.drive]]) ends the review ([[FixerHaltMessage]], or
    * [[AllTriagedMessage]] when the fixer was handed nothing), with no re-check
    * of the lint gate or the checks.
    */
  case Halt

/** Announce the fix turn's counts and, for a loop that goes on, that another
  * round follows. Also names the fixer's replies that matched no single finding
  * it was handed — the visible sign of a degraded fix turn, whose entries are
  * otherwise dropped.
  */
private[review] def announceFixTurn(
    outcome: ReconciledFixOutcome,
    next: AfterFixTurn
)(using ctx: FlowContext): Unit =
  if outcome.unresolvedEchoes.nonEmpty then
    orca.display(
      s"Fixer named ${outcome.unresolvedEchoes.mkString(", ")}, " +
        "which matched no single finding it was handed"
    )
  val nextRound = next match
    case AfterFixTurn.ReviewFixes      => "; reviewing again after the fixes"
    case AfterFixTurn.ReviewRejections =>
      "; reviewing again to show the reviewers what was rejected"
    case AfterFixTurn.Stop | AfterFixTurn.Halt => ""
  orca.display(
    s"Fixed ${outcome.fixed.size}, declined ${outcome.declined.size}, " +
      s"follow-ups ${outcome.followUps.size}, " +
      s"not a problem ${outcome.rejections.size}$nextRound"
  )

/** All cross-round state for `reviewAndFixLoop`, in one immutable record.
  * `history` is consulted by [[ReviewerSelector]]; `sessions` holds one
  * [[SessionEntry]] per reviewer that has run at least once; `lintChat` is
  * whatever conversation the last [[lint]] call handed back as safe to resume.
  */
private case class ReviewLoopState(
    history: List[ReviewBatch],
    sessions: Map[ReviewerId, SessionEntry],
    lintChat: Option[Lint.Summariser]
):
  def afterRound(
      reviewers: List[RoundContribution],
      lintChat: Option[Lint.Summariser]
  ): ReviewLoopState =
    ReviewLoopState(
      history = ReviewBatch(
        reviewers.map(c => (c.entry, ReviewResult(c.findings.map(_.finding))))
      ) :: history,
      sessions = sessions ++ reviewers.map(c => c.entry.id -> c.session),
      lintChat = lintChat
    )

private object ReviewLoopState:
  val empty: ReviewLoopState = ReviewLoopState(
    history = Nil,
    sessions = Map.empty,
    lintChat = None
  )

/** What one reviewer contributed to a round: its findings, keyed as the fixer
  * will see them, and its [[SessionEntry]] as the round left it.
  */
private case class RoundContribution(
    entry: RosterEntry,
    findings: List[KeyedFinding],
    session: SessionEntry
)

/** What the scope arbiter's triage ([[ReviewFixLoop]]'s `triaged`) leaves for a
  * fix turn: the findings the fixer is handed, the follow-ups and the findings
  * closed as not a problem.
  */
private case class Triaged(
    fixNow: List[IdentifiedFinding],
    followUps: List[OpenFinding],
    dropped: List[RejectedFinding]
)

/** What the lint command gate ([[Lint]], run alongside the reviewers)
  * contributed to a round: its keyed findings and the conversation [[lint]]
  * handed back as safe to resume.
  */
private case class LintContribution(
    findings: List[KeyedFinding],
    resumableSummariser: Option[Lint.Summariser]
)

/** The lint gate this round, paired with the conversation its summary runs on,
  * so neither can go missing without the other.
  */
private case class LintRound(gate: Lint, summariser: Lint.Summariser)

/** What one source — a check, or the lint gate — reported in a run, keyed as
  * the fixer will see it.
  */
private case class SourceFindings(
    source: GateSource,
    findings: List[KeyedFinding]
)

/** What [[ReviewFixLoop.recheckAfterFix]] returns: the defects ([[Defect]]) its
  * first gate run reported, which its gate-scoped fix turn judged; the ids that
  * turn fixed, rejected as not a problem or declined, whose earlier entries
  * give way to its verdict; those rejections, and what the lint gate or a check
  * still reports after it.
  */
private case class RecheckOutcome(
    reported: Set[Defect],
    judged: Set[FindingId],
    rejected: List[RejectedFinding],
    stillFailing: List[OpenFinding]
)

/** One re-run of the lint gate and the checks after a single pass's fix turn,
  * and the lint conversation it hands back as safe to resume.
  */
private case class Recheck(
    sources: List[SourceFindings],
    lintChat: Option[Lint.Summariser]
):
  def isClean: Boolean = sources.forall(_.findings.isEmpty)

/** Of `identified`, each id a gate reported, with the gates that did. */
private def gateSourcesOf(
    identified: List[IdentifiedFinding]
): Map[FindingId, List[GateSource]] =
  identified
    .collect(f =>
      f.keyed.origin match
        case FindingOrigin.Gate(source) => f.id -> source
    )
    .groupMap(_._1)(_._2)
    .view
    .mapValues(_.distinct)
    .toMap

/** `rejected` without the rejections `findings` report again, as the same
  * defect: the verdict on the re-report replaces each.
  */
private def standingRejections(
    rejected: List[RejectedFinding],
    findings: List[IdentifiedFinding]
): List[RejectedFinding] =
  val reported = findings.map(_.finding.defect).toSet
  rejected.filterNot(r => reported(r.defect))

/** Of `identified`, the ids a reviewer reported. One id covers every copy of a
  * defect, so an id counts when any of its copies came from a reviewer.
  */
private def reviewerReported(
    identified: List[IdentifiedFinding]
): Set[FindingId] =
  identified.filter(_.keyed.origin == FindingOrigin.Reviewer).map(_.id).toSet

/** One review round's outcome: what the reviewers reported and what the lint
  * gate and the checks reported, keyed as the fixer will see them, and the
  * state to carry into the next round.
  */
private case class RoundOutcome(
    reviewerFindings: List[KeyedFinding],
    gateFindings: List[SourceFindings],
    state: ReviewLoopState
):
  /** What the lint gate and the checks reported, in the order the fixer is
    * handed it.
    */
  def gated: List[KeyedFinding] = gateFindings.flatMap(_.findings)

  /** Whether `entry` records a lint or check failure
    * ([[OpenReason.StillFailing]], [[OpenReason.NotAProblemButFailing]]) that
    * this round cleared: every source it names ran, and none reported a finding
    * `identified` gives its id.
    */
  def clearedGateFailure(
      entry: OpenFinding,
      identified: List[IdentifiedFinding]
  ): Boolean =
    val ran = gateFindings.map(_.source).toSet
    val sources = entry.reason match
      case OpenReason.StillFailing(s)             => s
      case OpenReason.NotAProblemButFailing(s, _) => s
      case OpenReason.Declined(_) | OpenReason.OutOfScope(_) |
          OpenReason.NoFixes | OpenReason.Unaccounted |
          OpenReason.CapReached(_) | OpenReason.Custom(_) =>
        Nil
    sources.nonEmpty && sources.forall(ran) &&
    !identified.exists(_.id == entry.id)

/** Run reviewers in parallel against `task`, gather per-reviewer outcomes, hand
  * the findings the scope arbiter leaves to fix to the coder through
  * `coderSession`'s seeded, structured door, and loop. `reviewerSelection`
  * decides which reviewers run each round; the default narrows to the reviewers
  * that reported last round, so a reviewer that goes quiet won't see the fixes
  * made after it stopped running (see [[ReviewerSelector]]).
  *
  * `coderSession` is the coder's durable [[FlowSession]] (obtain it once with
  * `agent.session(name, seed)`). Each fix turn goes through
  * [[FlowSession.resultAs]]`.autonomous.run`, so a coder whose backend
  * conversation is fresh or lost-on-resume is re-primed with the recorded seed
  * and progress preamble, and its learned wire id is persisted.
  *
  * Before each fix turn, `scopeArbiter` triages the round's new reviewer
  * findings against `userRequest`: fix now; follow-up — still open, with the
  * arbiter's reason; or not a problem — a duplicate, wrong, or not worth a
  * follow-up, rejected like the fixer's own. Neither of the last two is handed
  * to the fixer. A finding a gate reported, or one re-reporting an open entry,
  * skips triage. The fixer reports which findings it fixed and which it
  * refused, with a reason: declined or not a problem (resolved, returned in
  * [[OpenFindings.notAProblem]]). The loop re-evaluates when something was
  * fixed, or when the fixer rejected a reviewer's finding as not a problem, so
  * the reviewers see the rejection; the arbiter's closures alone don't run
  * another round. Otherwise there is nothing new for the reviewers to see, so
  * the loop halts. Rejections of what only the lint gate or a check reported
  * don't count ([[LoopShape.afterFix]]).
  *
  * Everything still open goes to the next round's reviewers, each with the
  * reason recorded for it, so a reviewer knows a finding was considered and
  * refused rather than missed — the one thing in the loop it could not have
  * worked out by reading the code. Follow-ups are listed apart, as decided: a
  * later finding identified to one never reaches the fixer. So are the findings
  * rejected as not a problem, by the fixer or at triage, without ids: a
  * reviewer that thinks one is real reports it again, as a new finding or under
  * the id of an open entry for the same defect. The `fixed` titles are not
  * shown: a reviewer told its finding was fixed is handed the answer it exists
  * to work out for itself. A refusal the fixer later reverses drops out of the
  * open set the round the fix is observed.
  *
  * Nothing still open is lost at any exit: whatever the fixer declined or the
  * arbiter made a follow-up comes back in the returned [[OpenFindings]] with a
  * reason, and is printed at the exit. What it left unmentioned comes back when
  * that fix turn ends the review; when the loop goes on, a reviewer reports it
  * again if it is still real ([[ReconciledFixOutcome]]). Its `notAProblem`
  * holds the `priorReviews`' plus this loop's own rejections, also when the
  * review is skipped. A rejection reported again with the same title and
  * location ([[Defect]]) leaves it: the verdict on the re-report replaces it.
  * Some gate findings' rejections stay open instead
  * ([[OpenReason.NotAProblemButFailing]]).
  */
def reviewAndFixLoop(
    coderSession: FlowSession,
    reviewers: List[ReviewerAgent[?]],
    /** The work under review. Reviewers are shown its title and its
      * description, alongside `userRequest`, each labelled — so a reviewer can
      * tell what the user asked for apart from what the planner decided, and
      * report a finding against the planned choice. A flow with no planning
      * stage passes its prompt as the title and an empty description.
      */
    task: Task,
    /** What the user asked for, shown to reviewers alongside the task and to
      * the scope arbiter. Defaults to the run's prompt; a flow whose prompt is
      * only a pointer — an issue reference, say — passes the text it points at
      * instead.
      */
    userRequest: Option[String] = None,
    /** The agent that triages each round's new reviewer findings against
      * `userRequest` into fix now, follow-up or not a problem, run read-only.
      * `None` uses the flow's `planningAgent`: triage is a scope decision, and
      * reviewers only report.
      */
    scopeArbiter: Option[Agent[?]] = None,
    /** Which reviewers run each round — see [[ReviewerSelector]] for the
      * shipped variants and how each trades coverage for tokens.
      */
    reviewerSelection: ReviewerSelector = ReviewerSelector.default,
    /** Shell commands run in order before each review round so reviewers and
      * the lint see formatted code and the committed tree stays formatted. Each
      * runs via `bash -c` in `ctx.workDir`; a nonzero exit is reported but
      * doesn't abort the round. The default resolves the project's
      * `ctx.stackSettings.format` (ADR 0019); `Configured.Off` skips
      * formatting, `Configured.Use(...)` overrides the settings.
      */
    formatCommands: Configured[List[String]] = Configured.FromSettings,
    /** Commands + summariser agent for the lint gate run alongside the
      * reviewers each round (see [[Lint]]). The default builds the gate from
      * the project's `ctx.stackSettings.lint` with `reviewAgent.cheap` as the
      * summariser; empty settings build no gate. `Configured.Off` skips
      * linting, `Configured.Use(Lint(...))` overrides the settings.
      */
    lint: Configured[Lint] = Configured.FromSettings,
    /** Scala checks run each round before the reviewers, one at a time (see
      * [[ReviewCheck]]); their findings go to the fixer with the reviewers'.
      */
    checks: List[ReviewCheck] = Nil,
    /** How many fix turns before the loop gives up, folding whatever is still
      * open into the returned [[OpenFindings]]. Counts fix turns, not rounds —
      * see [[LoopShape.Converge]].
      */
    maxFixTurns: Int = DefaultMaxFixTurns,
    fixInstructions: String = ReviewLoopPrompts.Fix,
    scopeInstructions: String = ReviewLoopPrompts.Scope,
    /** Where the change set under review comes from: sampled from the enclosing
      * stage each round, sampled from where the whole run started, or read from
      * a file the caller wrote. The choice changes what reviewers and the
      * selector are told, not just the diff text — see [[ReviewDiff]].
      */
    diff: ReviewDiff = ReviewDiff.SampleFromStage,
    /** What earlier reviews returned — typically per-task [[reviewThenFix]]
      * calls, handed to a whole-run final loop. Their findings seed this loop's
      * open set: shown to reviewers from round one so already-answered findings
      * aren't re-reported from scratch, and returned at exit (minus any since
      * fixed, and a lint or check failure once a round runs every source it
      * names without it being reported again) alongside this loop's own. Each
      * keeps the location the earlier loop recorded, so a seeded entry the exit
      * block names still points at the code. Two entries stay two unless they
      * share title and location, which makes them one defect. Their
      * `notAProblem` rejections are shown to reviewers from round one, so one
      * that disagrees can report the finding again, and returned in
      * [[OpenFindings.notAProblem]] alongside this loop's own.
      */
    priorReviews: List[OpenFindings] = Nil
)(using
    ctx: FlowContext,
    ev: InStage,
    fc: FlowControl,
    ws: WorkspaceWrite,
    host: Host
): OpenFindings =
  val seededOpen =
    IdentifiedFinding.withSeedIds(priorReviews.flatMap(_.findings))
  val priorNotAProblem = priorReviews.flatMap(_.notAProblem)
  // Resolved at loop entry, so the loop carries a plain commit hash rather
  // than `fc`.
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
      OpenFindings(
        seededOpen,
        skipped = Some(skipped),
        notAProblem = priorNotAProblem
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
          diffSource = source
        )
      ).drive(LoopShape.Converge(maxFixTurns), seededOpen, priorNotAProblem)

/** One review round over the enclosing stage's changes and, if it found
  * anything, one fix turn — then done. The fixer's `fixed` claims are taken on
  * trust here, which is the trade [[reviewAndFixLoop]] exists to avoid making.
  * The exceptions are the lint gate and the checks: machine-checkable, so when
  * the fix turn reports a fix they are re-run over the fixer's edits and
  * re-driven once, by a fix turn scoped to what they report, if they still fail
  * — reviewer findings alone stay single-pass. A fix turn that reports no fix
  * ends the pass without the re-run. Use this per task, where a later stage
  * reviews the same code again with fresh eyes — a whole-run final
  * [[reviewAndFixLoop]], say, which is what verifies these fixes. Pay for the
  * loop where nothing else re-reviews the result (ADR 0022 §2).
  *
  * Reviewers are picked once by [[ReviewerSelector.agentDriven]] and run once,
  * alongside the lint gate; see [[reviewAndFixLoop]] for what each of the
  * shared parameters means and how the review turns are framed.
  *
  * Nothing is silently dropped: what the fixer declined or never reported on
  * (unless the gate-scoped fix turn then gives it a verdict — the last re-run
  * then decides), what the arbiter made a follow-up, and what the lint gate or
  * a check still reports after its re-run, come back in the returned
  * [[OpenFindings]] with a reason, and all are printed at the exit.
  * `notAProblem` holds what either fix turn rejected as not a problem, except a
  * finding the last re-run still reports with the same normalised title and
  * full location ([[Defect]]): that failure takes precedence and is recorded as
  * [[OpenReason.StillFailing]]. A report at another location leaves the
  * rejection in place beside its own `StillFailing` entry. A rejection the
  * first re-run reports again, as the same defect, gives way to the verdict of
  * the fix turn scoped to it. A fix turn that reports no fix skips the re-run
  * ([[OpenReason.NotAProblemButFailing]]). The reviewers' findings are triaged
  * by `scopeArbiter` first, as in [[reviewAndFixLoop]].
  */
def reviewThenFix(
    coderSession: FlowSession,
    reviewers: List[ReviewerAgent[?]],
    task: Task,
    userRequest: Option[String] = None,
    scopeArbiter: Option[Agent[?]] = None,
    formatCommands: Configured[List[String]] = Configured.FromSettings,
    lint: Configured[Lint] = Configured.FromSettings,
    /** Run as in [[reviewAndFixLoop]], and again after the fix turn like the
      * lint gate — so a check can run three times in one pass: in the round,
      * after the fix turn, and after the fix turn scoped to what it reported.
      */
    checks: List[ReviewCheck] = Nil
)(using
    ctx: FlowContext,
    ev: InStage,
    fc: FlowControl,
    ws: WorkspaceWrite,
    host: Host
): OpenFindings =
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
      diffSource = ReviewDiffSource.stage(ctx.git, fc.stageBaseCommit)
    )
  ).drive(LoopShape.SinglePass, priorOpen = Nil, priorNotAProblem = Nil)

/** The format commands an entry point runs each round, resolved at entry (ADR
  * 0019) so what it hands the loop is plain data.
  */
private def resolveFormat(
    ctx: FlowContext,
    formatCommands: Configured[List[String]]
): List[String] =
  formatCommands match
    case Configured.FromSettings => ctx.stackSettings.format
    case Configured.Off          => Nil
    case Configured.Use(cs)      => cs

/** The lint gate an entry point runs alongside its reviewers, resolved at entry
  * like [[resolveFormat]]. Empty settings ≡ no gate: no `Lint` value is built
  * (and `ctx.reviewAgent` is not resolved), exactly like `Off`.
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

/** What both entry points hand [[ReviewFixLoop]], so its constructor doesn't
  * mirror their parameters field-for-field. See [[reviewAndFixLoop]]'s
  * parameter docs for each field; `formatCommands` and `lintGate` hold values
  * `Configured` already resolved, and `userRequest` holds the caller's override
  * or, failing that, the run's `ctx.userPrompt`. The fix-turn cap is not here:
  * it belongs to [[LoopShape.Converge]], not to a round.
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
    diffSource: ReviewDiffSource
)

/** Implementation of [[reviewAndFixLoop]] and [[reviewThenFix]]: one instance
  * per invocation holds the loop-constant [[ReviewLoopConfig]] (fields imported
  * below), so the per-round logic reads as plain methods. Construct and call
  * [[drive]].
  *
  * All cross-round state lives in one immutable [[ReviewLoopState]] threaded
  * explicitly through [[drive]] (no captured `var`): reviewers fan out within a
  * round but each fork reads the snapshot it was handed and the next state is
  * computed once after they all return — no concurrent mutation.
  */
private[review] class ReviewFixLoop(
    config: ReviewLoopConfig
)(using
    ctx: FlowContext,
    ev: InStage
):
  import config.*

  private val roster: List[RosterEntry] = RosterEntry.roster(reviewers)

  private val framing: ReviewFraming =
    ReviewFraming(task, userRequest, diffSource.coverage)

  // Displayed for the lint gate's own findings, and the identity its LLM runs
  // are tagged with.
  private val lintName: String = GateSource.Lint.describe

  /** What one fork of the round's fan-out came back with — the same
    * contribution the loop state folds in, tagged with which kind of agent
    * produced it.
    */
  private enum AgentOutcome:
    case Reviewer(contribution: RoundContribution)
    case Lint(contribution: LintContribution)

  /** Run every active reviewer plus the optional lint summariser concurrently,
    * emitting one Step per agent as it finishes. State is a parameter, not a
    * closure capture, so the parallel block never reads a moving var.
    * LLM-internal events emit from fork threads; [[OrcaListener]]
    * implementations must be thread-safe.
    *
    * The diff is sampled once per call so every reviewer in the round sees the
    * same payload. `open` is every finding still open — each with the reason
    * recorded for it — and `notAProblem` every finding rejected as not a
    * problem, by the fixer or at triage, both delivered to this round's
    * reviewers.
    */
  private def runReviewersAndLint(
      active: List[RosterEntry],
      currentState: ReviewLoopState,
      open: List[OpenFinding],
      notAProblem: List[RejectedFinding]
  )(using Host): RoundOutcome =
    // A resumed reviewer that isn't handed the change set falls back to its own
    // `git diff HEAD`, which is empty as soon as the fixer commits — and an
    // empty diff reads as "nothing changed", so it reports clean without seeing
    // the fix.
    // Sampled here on the collecting thread, so the fan-out receives plain
    // data.
    val current =
      if active.isEmpty then DiffSample.empty else diffSource.sample()

    // Rounds already recorded, so this one is the next — the number the trace
    // labels each reviewer's prompt with.
    val round = currentState.history.size + 1

    // Each agent's key index is its position here — fixed before the fan-out.
    val reviewerTasks: List[() => AgentOutcome] =
      active.zipWithIndex.map: (e, agentIndex) =>
        val stored = currentState.sessions.get(e.id)
        () =>
          val (result, session) =
            ReviewerTurn.run(
              e,
              stored,
              current,
              framing,
              open,
              notAProblem,
              round
            )
          AgentOutcome.Reviewer(
            RoundContribution(
              e,
              KeyedFinding.forAgent(
                agentIndex,
                FindingOrigin.Reviewer,
                result.findings
              ),
              session
            )
          )

    // Resolved outside the fork below so the next state carries the
    // conversation even on a round that short-circuits before any turn; minting
    // one reserves an id and contacts nothing.
    val lintRound: Option[LintRound] = lintGate.map: gate =>
      LintRound(gate, currentState.lintChat.getOrElse(lintSummariser(gate)))

    val lintTaskOpt: Option[() => AgentOutcome] =
      lintRound.map: r =>
        () =>
          val report =
            lint(r.gate.commands, r.summariser, ReviewLoopPrompts.SummariseLint)
          AgentOutcome.Lint(
            LintContribution(
              // Lint findings come last in the fix list, so it takes the index
              // after the last reviewer.
              KeyedFinding.forAgent(
                active.size,
                FindingOrigin.Gate(GateSource.Lint),
                report.result.findings
              ),
              report.resumableSummariser
            )
          )

    // Lint goes first because `mapParUnordered` draws in order: at the cap the
    // gate would otherwise wait for a reviewer to finish, and a round where the
    // two must make progress together would stall. `collectRound` keys
    // reviewers by id and picks lint out by type, so the order reaches nothing
    // downstream.
    val tasks = lintTaskOpt.toList ++ reviewerTasks
    if tasks.isEmpty then RoundOutcome(Nil, Nil, currentState)
    else
      val outcomes: List[AgentOutcome] =
        // The fan out the file header's capture checking guards. The width is
        // fixed, not `tasks.size`: the roster is user-extensible (ADR 0023) and
        // each task is an agent subprocess. `collectRound` restores configured
        // order from completion order, so narrowing costs latency only.
        mapParUnordered(tasks.size.min(MaxConcurrentReviewTasks))(tasks)(
          _.apply()
        ):
          // Display the bare slug — the `reviewer` role tag is a cost-report
          // grouping detail, not part of what the user sees.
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
      collectRound(active, currentState, outcomes)

  /** Fold the round's completed outcomes into the next state and the findings
    * the fixer is handed. Reviewer contributions are put back into `active`
    * order: the fan-out completes unordered, and downstream output — the merged
    * finding list, the recorded `OpenFindings` — should not depend on which
    * agent happened to finish first.
    */
  private def collectRound(
      active: List[RosterEntry],
      currentState: ReviewLoopState,
      outcomes: List[AgentOutcome]
  ): RoundOutcome =
    val byId = outcomes.collect { case AgentOutcome.Reviewer(c) =>
      c.entry.id -> c
    }.toMap
    val contributions = active.flatMap(e => byId.get(e.id))
    val lint = outcomes.collectFirst { case AgentOutcome.Lint(c) => c }
    val reviewed = contributions.flatMap(_.findings)
    RoundOutcome(
      reviewerFindings = reviewed,
      gateFindings =
        lint.toList.map(c => SourceFindings(GateSource.Lint, c.findings)),
      state = currentState.afterRound(
        contributions,
        lint.flatMap(_.resumableSummariser)
      )
    )

  /** Run the format commands, in order, in `ctx.workDir`. A nonzero exit is
    * reported as a `Step`; it stops neither the commands after it nor the
    * review, and repeats every round the command keeps failing.
    *
    * Why formatting sits here rather than in its own stage or commit: ADR 0024.
    *
    * Takes [[WorkspaceWrite]] because it rewrites the tree (ADR 0018 §2.2), and
    * because that token is fork-opaque: moving this step into the reviewer
    * fan-out becomes a compile error rather than a race with the reviewers
    * reading the tree.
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

  /** A fresh conversation for the lint gate's summary. Its tokens are grouped
    * under the same `reviewer` cost role as the reviewers; the tagged copy
    * stays local to this loop.
    */
  private def lintSummariser(gate: Lint)(using Random): Lint.Summariser =
    Lint.summariser(
      gate.agent.withName(lintName).withRole(ReviewerPrompts.Role)
    )

  /** Run the checks in order, emitting one Step per check as it finishes. Each
    * check's findings are keyed as one agent's, the first at `firstAgentIndex`.
    */
  private def runChecks(firstAgentIndex: Int)(using
      Host
  ): List[SourceFindings] =
    if checks.nonEmpty then
      ctx.emit(
        OrcaEvent.Step(s"Running checks: ${checks.map(_.name).mkString(", ")}")
      )
    checks.zipWithIndex.map: (check, i) =>
      val findings =
        KeyedFinding.forAgent(
          firstAgentIndex + i,
          FindingOrigin.Gate(GateSource.Check(check.name)),
          check.evaluate().findings
        )
      ctx.emit(OrcaEvent.Step(formatReviewerOutcome(check.name, findings)))
      SourceFindings(GateSource.Check(check.name), findings)

  /** One review round: format the tree, run the checks, narrow the roster with
    * the prepared `selectRound`, and fan the active reviewers out alongside the
    * lint gate. Returns what they reported plus the state to carry forward — a
    * round is a function of the state it is handed, so it can be run once or in
    * a loop.
    *
    * `open` is what the round's reviewers are shown as still open, each with
    * the reason recorded for it, and `notAProblem` what they are shown as
    * rejected as not a problem.
    */
  private def evaluate(
      state: ReviewLoopState,
      selectRound: List[ReviewBatch] -> List[RosterEntry],
      open: List[OpenFinding],
      notAProblem: List[RejectedFinding]
  )(using WorkspaceWrite, Host): RoundOutcome =
    // Format before reviewing so the implementation's and each fix's edits are
    // cleaned up before reviewers and the lint see them, and the committed tree
    // stays formatted.
    formatWorkspace()
    // The selector returns roster entries only, so no membership defence is
    // needed — just collapse an accidental duplicate so a reviewer runs at most
    // once per round. An empty selection stays empty: no reviewers run, and
    // the round finds only what lint and the checks report — the loop never
    // resurrects the roster behind the selector's back.
    val active = selectRound(state.history).distinctBy(_.id)
    // Before the fan-out, so a check timing or building the code doesn't compete
    // with lint and the reviewers. Keyed after the reviewers and the lint gate,
    // the order the fixer is handed them in.
    val checkFindings = runChecks(active.size + lintGate.size)
    // The same names the per-agent Steps use, in selection order with the lint
    // gate last; those Steps arrive in completion order, not this one.
    val agentNames =
      active.map(_.name.value) ++ Option.when(lintGate.isDefined)(lintName)
    if agentNames.nonEmpty then
      ctx.emit(
        OrcaEvent.Step(
          s"Running ${TextUtil.pluralize(agentNames.size, "review agent")}: " +
            agentNames.mkString(", ")
        )
      )
    // Say so when a round runs nobody though reviewers are configured: absent
    // lint and check findings the loop then converges, which is otherwise
    // indistinguishable from a clean review.
    if active.isEmpty && roster.nonEmpty then
      ctx.emit(
        OrcaEvent.Step("reviewer selection returned no reviewers this round")
      )
    val reviewed = runReviewersAndLint(active, state, open, notAProblem)
    reviewed.copy(gateFindings = reviewed.gateFindings ++ checkFindings)

  // Routed through the durable [[FlowSession]] door: a coder whose backend
  // conversation is fresh or lost gets the seed + progress preamble re-applied
  // and its learned wire id persisted.
  private def fix(findings: List[IdentifiedFinding])(using
      fc: FlowControl,
      ws: WorkspaceWrite,
      host: Host
  ): FixOutcome =
    val request =
      FixRequest(
        instructions = fixInstructions,
        findings = findings.map(_.keyed)
      )
    ReviewLogging.fix(request)
    coderSession.resultAs[FixOutcome].run(request, PromptEvent.Suppress)

  /** One fix turn over `findings`: triage the new reviewer findings
    * ([[triaged]]), hand the rest to the coder, reconcile its reply against
    * what it was handed ([[FixOutcome.reconcile]]), decide what follows as
    * `shape` says ([[LoopShape.afterFix]]), and announce both. `recorded` is
    * what is already open: its ids skip triage. The arbiter is shown it and
    * `notAProblem`, what was rejected so far. A single pass's fixer edits are
    * formatted here, since no round will, and the enclosing stage is about to
    * commit them.
    *
    * `fc`/`ws` are method parameters, not fields — see the file header.
    */
  private def fixTurn(
      findings: List[IdentifiedFinding],
      shape: LoopShape,
      recorded: List[OpenFinding],
      notAProblem: List[RejectedFinding]
  )(using
      fc: FlowControl,
      ws: WorkspaceWrite,
      host: Host
  ): (ReconciledFixOutcome, AfterFixTurn) =
    val triage = triaged(findings, recorded, notAProblem)
    val outcome =
      (if triage.fixNow.isEmpty then ReconciledFixOutcome.empty
       else
         FixOutcome.reconcile(
           triage.fixNow,
           fix(triage.fixNow)
         )
      ).copy(followUps = triage.followUps, dropped = triage.dropped)
    val next = shape.afterFix(outcome, reviewerReported(triage.fixNow))
    announceFixTurn(outcome, next)
    shape match
      case LoopShape.SinglePass  => formatWorkspace()
      case LoopShape.Converge(_) => ()
    (outcome, next)

  /** `findings` split by the scope arbiter ([[ScopeArbiter.rule]]), shown
    * `recorded` and `notAProblem`, into those the fixer is handed, the
    * follow-ups and those it closed as not a problem, with the arbiter's
    * reasons. Only a finding no gate reported and whose id is not in `recorded`
    * is triaged; the rest go to the fixer.
    */
  private def triaged(
      findings: List[IdentifiedFinding],
      recorded: List[OpenFinding],
      notAProblem: List[RejectedFinding]
  )(using
      fc: FlowControl,
      host: Host
  ): Triaged =
    val settled = recorded.map(_.id).toSet
    val gated = gateSourcesOf(findings).keySet
    val candidates = findings.filterNot(f => settled(f.id) || gated(f.id))
    if candidates.isEmpty then Triaged(findings, Nil, Nil)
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
          recorded = recorded,
          notAProblem = notAProblem,
          findings = candidates
        )
      )
      orca.display(verdicts.summary)
      val candidateIds = candidates.map(_.id).toSet
      Triaged(
        fixNow =
          findings.filter(f => !candidateIds(f.id) || verdicts.fixNow(f.id)),
        followUps = verdicts.followUps,
        dropped = verdicts.dropped
      )

  /** Run the selector's gated effects (e.g. the
    * [[ReviewerSelector.agentDriven]] picker's LLM call) ONCE, at entry, inside
    * the caller's stage, and return the pure per-round narrowing [[evaluate]]
    * applies.
    */
  private def prepareSelection()(using
      Host
  ): List[ReviewBatch] -> List[RosterEntry] =
    reviewerSelection.prepare(roster, task.title, diffSource.sample().paths)

  /** Run [[evaluate]] and [[fixTurn]] rounds as `shape` says and return what is
    * left open, threading the immutable [[ReviewLoopState]] (reviewer history +
    * sessions) from round to round.
    *
    * A round that finds nothing ends the loop, as does a fix turn that gives no
    * reason to review again ([[AfterFixTurn.Halt]], recording what the fixer
    * did not mention as [[OpenReason.NoFixes]] and keeping the reasons of its
    * declines and follow-ups); [[LoopShape.afterFix]] decides which fix turns
    * those are. A converging loop also stops at its cap
    * ([[OpenReason.CapReached]]). A single pass whose fix turn reports a fix
    * stops after it ([[exitUnreviewed]]), re-checking only the lint gate and
    * the checks and recording what the fixer did not report on as
    * [[OpenReason.Unaccounted]]; one that reports no fix halts. What a fix turn
    * rejects as not a problem leaves the open set and is returned in
    * [[OpenFindings.notAProblem]], except a gate finding's rejection on a halt
    * ([[exitHalted]]).
    *
    * `priorOpen` starts the open set, each entry already given its id, and
    * `priorNotAProblem` the not-a-problem list — see [[reviewAndFixLoop]]'s
    * `priorReviews`.
    *
    * `fc`/`ws` are method parameters, not fields — see the file header.
    */
  def drive(
      shape: LoopShape,
      priorOpen: List[OpenFinding],
      priorNotAProblem: List[RejectedFinding]
  )(using fc: FlowControl, ws: WorkspaceWrite, host: Host): OpenFindings =
    // A progress marker, not a committing stage: the enclosing implement-task
    // stage already names the work and owns the commit (ADR 0018 §2.2).
    orca.display("Review & fix")
    // Two-phase selection: the pick happens once here, at start; what the
    // rounds get is the pure narrowing, passed to `evaluate` so a round stays a
    // function of its inputs.
    val selectRound: List[ReviewBatch] -> List[RosterEntry] = prepareSelection()
    @scala.annotation.tailrec
    def loop(
        accumulated: List[OpenFinding],
        rejected: List[RejectedFinding],
        round: Int,
        state: ReviewLoopState
    ): OpenFindings =
      // Only a loop numbers its rounds; a single pass has one.
      shape match
        case LoopShape.Converge(_) =>
          orca.display(s"Round $round")
        case LoopShape.SinglePass => ()
      // `accumulated` doubles as the open set sent to this round's reviewers:
      // the seeds plus the fixer's declines and the follow-ups, minus
      // any since resolved. The whole set rather than the last round's, so a
      // reviewer first activated in round three still learns what was settled
      // in round one. Not split per reviewer — a [[FixOutcome]] doesn't say
      // which reviewer reported what. `rejected` is what was rejected as not
      // a problem, by the fixer or at triage, shown to the reviewers as well.
      val evaluated = evaluate(state, selectRound, accumulated, rejected)
      val identified = IdentifiedFinding.identify(
        round = round,
        open = accumulated,
        findings = evaluated.reviewerFindings ++ evaluated.gated
      )
      // A gate failure whose every source ran this round without reporting it
      // again is cleared.
      val current =
        accumulated.filterNot(f => evaluated.clearedGateFailure(f, identified))
      val findings = withoutFollowUps(identified, current)
      val standing = standingRejections(rejected, findings)
      if findings.isEmpty then
        exitWith(cleanExitMessage(current, round), current, rejected)
      else
        shape match
          // Round N follows N - 1 fix turns.
          case LoopShape.Converge(max) if round > max =>
            exitWith(
              capExitMessage(max),
              recordOpen(
                existing = current,
                additions = findings.map(_.open(OpenReason.CapReached(max)))
              ),
              standing
            )
          case _ =>
            val (outcome, next) =
              fixTurn(
                findings,
                shape,
                recorded = current,
                notAProblem = rejected
              )
            next match
              case AfterFixTurn.Halt =>
                exitHalted(
                  current,
                  outcome,
                  gateSourcesOf(findings),
                  standing
                )
              // Both continue paths leave out what the fixer did not report
              // on: the next round's reviewers re-report it if it is still
              // real ([[ReconciledFixOutcome]]).
              case AfterFixTurn.ReviewFixes | AfterFixTurn.ReviewRejections =>
                // A rejection gives way only to a verdict on its re-report:
                // one the fixer left unaccounted leaves the open set, and the
                // rejection would vanish with it.
                val unaccounted = outcome.unaccounted.map(_.id).toSet
                val nowRejected =
                  standingRejections(
                    rejected,
                    findings.filterNot(f => unaccounted(f.id))
                  ) ++ outcome.rejections
                loop(
                  updateOpenFindings(
                    current,
                    outcome.resolved,
                    outcome.refusedOpen
                  ),
                  nowRejected,
                  round + 1,
                  evaluated.state
                )
              // Only a single pass stops here, and it starts with nothing
              // open or rejected and runs one round, so this turn's outcome
              // is the whole record.
              case AfterFixTurn.Stop =>
                exitUnreviewed(outcome, evaluated.state.lintChat)
    loop(priorOpen, priorNotAProblem, 1, ReviewLoopState.empty)

  /** End the loop after `outcome`, a fix turn that halts it, folded into
    * `current`. No gate runs after this turn, so the fixer's rejection of what
    * the lint gate or a check reported (`gateSources`) leaves that failure
    * open; the other rejections, the arbiter's included, join `standing`.
    */
  private def exitHalted(
      current: List[OpenFinding],
      outcome: ReconciledFixOutcome,
      gateSources: Map[FindingId, List[GateSource]],
      standing: List[RejectedFinding]
  ): OpenFindings =
    val (failing, cleared) =
      outcome.notAProblem.partitionMap(r =>
        gateSources.get(r.finding.id) match
          case Some(sources) => Left(r -> sources)
          case None          => Right(r)
      )
    exitWith(
      if outcome.nothingHanded then AllTriagedMessage else FixerHaltMessage,
      updateOpenFindings(
        current,
        outcome.resolved -- failing.map((r, _) => r.finding.id),
        outcome.stillOpen(OpenReason.NoFixes) ++
          failing.map((r, sources) => r.stillFailing(sources))
      ),
      standing ++ outcome.dropped ++ cleared.map(_.rejected)
    )

  /** `identified` without the findings identified to a follow-up in `open`: a
    * follow-up is decided, so a re-report of it never reaches the fixer. Says
    * which it left out.
    */
  private def withoutFollowUps(
      identified: List[IdentifiedFinding],
      open: List[OpenFinding]
  ): List[IdentifiedFinding] =
    val followUps = open.filter(_.reason.isFollowUp).map(_.id).toSet
    val (dropped, kept) = identified.partition(f => followUps(f.id))
    if dropped.nonEmpty then
      orca.display(
        "Not sent to the fixer, already a follow-up: " +
          dropped.distinctBy(_.id).map(_.finding.title.value).mkString(", ")
      )
    kept

  /** End a single pass after `outcome`, a fix turn that fixed something,
    * re-checking only the gates ([[recheckAfterFix]]), starting from
    * `lintChat`. What it returns is [[reviewThenFix]]'s contract.
    */
  private def exitUnreviewed(
      outcome: ReconciledFixOutcome,
      lintChat: Option[Lint.Summariser]
  )(using fc: FlowControl, ws: WorkspaceWrite, host: Host): OpenFindings =
    val fixTurnOpen = outcome.stillOpen(OpenReason.Unaccounted)
    val rechecked = recheckAfterFix(lintChat, fixTurnOpen)
    val failing = rechecked.stillFailing
      .map(_.defect)
      .toSet
    exitWith(
      SinglePassMessage,
      recordOpen(
        existing = fixTurnOpen.filterNot(f => rechecked.judged(f.id)),
        additions = rechecked.stillFailing
      ),
      (outcome.rejections
        .filterNot(r => rechecked.reported(r.defect)) ++ rechecked.rejected)
        .filterNot(r => failing(r.defect))
    )

  /** Re-run the lint gate and the checks over the fix turn's edits — the
    * machine-checkable part the single pass would otherwise skip, letting a fix
    * that fails lint (or doesn't compile, or fails a check) land in the stage's
    * commit and break the tree later tasks build on. A failure other than a
    * follow-up gets ONE fix turn scoped to what failed and one last run of
    * every source, since a fix for one can break another; a run that reports
    * only follow-ups gets no fix turn. What still fails is returned — under a
    * warning Step — as open findings recording which sources still report each
    * ([[OpenReason.StillFailing]]) and where each points, alongside what that
    * turn judged and rejected. Reviewer findings stay single-pass.
    *
    * `lintChat` is the round's resumable lint conversation, if any. `open` is
    * what the fix turn left open; a finding the fixer declined that still fails
    * keeps its id when [[IdentifiedFinding.identify]] matches it. `fc`/`ws` are
    * method parameters, not fields — see the file header.
    */
  private def recheckAfterFix(
      lintChat: Option[Lint.Summariser],
      open: List[OpenFinding]
  )(using
      fc: FlowControl,
      ws: WorkspaceWrite,
      host: Host
  ): RecheckOutcome =
    val first = recheck(lintChat)
    val handed =
      withoutFollowUps(identifiedGated(first, round = 2, open), open)
    if handed.isEmpty then
      RecheckOutcome(
        reported = Set.empty,
        judged = Set.empty,
        rejected = Nil,
        stillFailing = stillFailingAfter(first, open)
      )
    else
      // The final gate run follows whatever this turn decides: it is what
      // tells the record what still fails.
      val reported = handed.map(_.finding.defect).toSet
      val (scoped, _) =
        fixTurn(
          handed,
          LoopShape.SinglePass,
          recorded = Nil,
          notAProblem = Nil
        )
      // A declined finding stays open only if the last run still reports it.
      val judged = scoped.resolved ++ scoped.refusedOpen.map(_.id)
      val rejected = scoped.notAProblem.map(_.rejected)
      val last = recheck(first.lintChat)
      RecheckOutcome(
        reported,
        judged,
        rejected,
        stillFailingAfter(last, open)
      )

  /** What `last`, a re-check's gate run, still reports, recorded as open —
    * announced under a warning Step when there is any. `open` is what the fix
    * turn left open.
    */
  private def stillFailingAfter(
      last: Recheck,
      open: List[OpenFinding]
  ): List[OpenFinding] =
    if last.isClean then Nil
    else
      val stillFailing = identifiedGated(last, round = 3, open)
      // Findings of one defect from two sources share an id; the record keeps
      // one entry for it, naming both.
      val sourcesOf = gateSourcesOf(stillFailing)
      ctx.emit(
        OrcaEvent.Step(
          "warning: still failing after the fix turn: " +
            stillFailing
              .flatMap(f => sourcesOf(f.id))
              .distinct
              .map(_.describe)
              .mkString(", ") +
            " — the stage commits with these findings open"
        )
      )
      stillFailing
        .distinctBy(_.id)
        .map(f => f.open(OpenReason.StillFailing(sourcesOf(f.id))))

  /** What `run` reported, given ids against `open` as round `round`'s.
    *
    * A re-check's first run's ids name what the scoped fix turn judged, which
    * leaves the open set; the last run's become the `StillFailing` entries.
    * They number their findings as rounds 2 and 3, so an id the last run mints
    * never names a finding the scoped turn answered. One `identify` over every
    * source, as in a round, so findings of one defect from two sources share an
    * id.
    */
  private def identifiedGated(
      run: Recheck,
      round: Int,
      open: List[OpenFinding]
  ): List[IdentifiedFinding] =
    IdentifiedFinding.identify(
      round = round,
      open = open,
      findings = run.sources.flatMap(_.findings)
    )

  /** Run the checks, then the lint gate, over the tree as it is now — both
    * orders as in a round: checks run first, lint's findings come before
    * theirs. `lintChat` is a lint conversation safe to resume, if any; the
    * result carries the one this run hands back.
    */
  private def recheck(lintChat: Option[Lint.Summariser])(using Host): Recheck =
    val checked = runChecks(firstAgentIndex = lintGate.size)
    lintGate match
      case None       => Recheck(checked, lintChat = None)
      case Some(gate) =>
        val report = lint(
          gate.commands,
          lintChat.getOrElse(lintSummariser(gate)),
          ReviewLoopPrompts.SummariseLint
        )
        val linted = KeyedFinding.forAgent(
          0,
          FindingOrigin.Gate(GateSource.Lint),
          report.result.findings
        )
        ctx.emit(OrcaEvent.Step(formatReviewerOutcome(lintName, linted)))
        Recheck(
          SourceFindings(GateSource.Lint, linted) :: checked,
          report.resumableSummariser
        )
