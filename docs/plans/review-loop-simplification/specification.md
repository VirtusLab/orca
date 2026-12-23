# Review loop simplification — specification

The review loop's algorithm is short: reviewers run in parallel, their findings
get ids, an arbiter triages them, a fixer fixes or refuses the rest, and what
was refused goes back to the reviewers. `ReviewLoop.scala` doesn't show it.
This makes the main loop read as those steps.

Most extra behaviour stays: seeds from earlier reviews, formatting, the lint
gate and checks, follow-ups being final, the fix-turn cap, and resolving replies
that omit or invent ids. In this document a **gate** is the lint gate or a
`ReviewCheck`.

## Why the code is hard to read

1. Nothing owns the record of findings. `drive` carries several overlapping
   lists and each exit combines them differently.
2. `reviewThenFix`'s re-check of the gates is a second fix loop with its own
   rules.
3. Gate rules are spread over about seven places, and an open finding doesn't
   say which gate reported it.
4. The algorithm starts at line 1060 of 1345.

## Decisions

Taken by the maintainer on 2026-12-23.

**A gate's findings are replaced each time it runs.** Every configured gate runs
in every round, so the loop drops their open findings before the round and the
gates report afresh. Nothing is matched by title. An `OpenFinding` names its
gate.

- Fixes a bug: a gate finding the fixer declined stays open after the gate
  passes, and reaches the PR.
- A repeated failure gets a new id each round.
- A gate finding the fixer rejects is always open, never in `notAProblem`.
- Reviewers are no longer shown open findings of gates that are about to run.
- A failure reported by two gates is two findings.

**A finding the fixer doesn't mention stays open**, as `Unaccounted`, whether or
not the loop goes on. This replaces `NoFixes`.

- The PR may list a finding that was fixed without the fixer saying so.
- A re-reported finding the fixer ignores loses its earlier reason. A disputed
  rejection the fixer ignores becomes open.

**`reviewThenFix` runs through the same loop**: reviewers in round 1 only, at
most two fix turns. This replaces `StillFailing`.

- When the second fix turn reports no fix, the gates don't run a third time and
  the finding keeps the fixer's reason.

**Upgrading during a run:** a saved stage result that uses a removed or changed
`OpenReason` no longer decodes, so that stage runs again on resume. Accepted, as
orca is 0.x.

## Target design

```scala
/** `gate` is the gate that reported it; `None` for a reviewer's. */
private[review] case class IdentifiedFinding(
    id: FindingId, gate: Option[GateSource], finding: ReviewFinding)

case class OpenFinding(
    id: FindingId, title: Title, reason: OpenReason,
    location: Option[Location], gate: Option[GateSource])

private[review] enum Verdict:
  case Fixed
  case Declined(reason: String)     // fixer
  case NotAProblem(reason: String)  // fixer or arbiter
  case FollowUp(reason: String)     // arbiter
  case Unanswered                   // the fixer didn't mention it

private[review] case class Decision(finding: IdentifiedFinding, verdict: Verdict)

/** What the review has on record. An id is in at most one list. */
private[review] case class RecordedFindings(
    open: List[OpenFinding], notAProblem: List[RejectedFinding]):
  def withoutGates(gates: Set[GateSource]): RecordedFindings
  def settle(decisions: List[Decision]): RecordedFindings
  def leaveOpen(findings: List[IdentifiedFinding], reason: OpenReason): RecordedFindings

private[review] enum LoopShape:
  case Converge(max: Int)
  case SinglePass
  def maxFixTurns: Int                      // max; 2
  def reviewersRunIn(round: Int): Boolean   // true; round == 1
```

`settle` is the only place a verdict changes the record:

| Verdict | Reviewer's finding | Gate's finding |
|---|---|---|
| `Fixed` | removed | removed |
| `Declined` | open, `Declined` | open, `Declined` |
| `NotAProblem` | rejected | open, `NotAProblemButFailing` |
| `FollowUp` | open, `OutOfScope` | can't happen: gates skip triage |
| `Unanswered` | open, `Unaccounted` | open, `Unaccounted` |

The loop:

```scala
@scala.annotation.tailrec
def loop(round: Int, recorded: RecordedFindings, reviewers: ReviewerState): ReviewOutcome =
  announceRound(shape, round)
  // The gates run every round and report afresh.
  val known = recorded.withoutGates(gates)
  val active = activeReviewers(shape, round, pick, reviewers.history)
  val report = reviewRound.run(active, known, reviewers)
  val findings = withoutFollowUps(report.findings, known)

  if findings.isEmpty then exit(Exit.Clean(round), shape, known)
  else if round > shape.maxFixTurns then
    val reason = OpenReason.CapReached(shape.maxFixTurns)
    exit(Exit.Cap, shape, known.leaveOpen(findings, reason))
  else
    // The arbiter closes duplicates and moves findings to follow-ups.
    val triaged = triage(findings, known)
    // The fixer fixes, declines or rejects the rest.
    val fixed = fix(triaged.fixNow)
    formatWorkspace()
    val settled = known.settle(triaged.decisions ++ fixed)
    // Again when the code changed, or to show reviewers a rejection.
    val again = fixed.exists(_.isFix) ||
      (shape.reviewersRunIn(round + 1) && fixed.exists(_.rejectsReviewerFinding))
    announceFixTurn(triaged.decisions ++ fixed, again && shape.reviewersRunIn(round + 1))
    if again then loop(round + 1, settled, report.reviewers)
    else exit(Exit.Halted(nothingHanded = triaged.fixNow.isEmpty), shape, settled)
```

The code before the loop picks the reviewers once, then formats once.

## Not changing

- Merging seeds that are one defect: a flow's `OpenFinding.custom` has the same
  id in two tasks.
- The lint gate's resumable conversation.
- The public signatures of `reviewAndFixLoop`, `reviewThenFix` and `reviewOnce`.

## Evidence

- The bug was reproduced with throwaway tests in both entry points.
- A skeleton of an earlier form of this loop compiled in `flow` under safe mode
  with separation checking, and a `WorkspaceWrite` captured in a fork was
  rejected. That form dropped the gates' findings after the round, not before.
- Not verified: the real round, the exits and the seeds under these types.
