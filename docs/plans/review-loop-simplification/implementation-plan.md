# Review Loop Simplification Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the review loop's main function read as its algorithm, and fix the gate finding that stays open after its gate passes.

**Architecture:** Behaviour changes come first, as small edits to the existing code (tasks 1–3). The refactoring follows, checked by tests that already pin the new behaviour (task 4). Files move last (task 5), so earlier diffs stay readable.

**Tech Stack:** Scala 3 safe mode with capture and separation checking, Ox, munit, sbt 2.

**Spec:** [specification.md](specification.md)

## Global Constraints

- One PR, one commit per task, in order. Each commit is green on its own. No co-author lines.
- Load the `direct-style-scala` skill before touching Scala. Read `.orca/reviewers/orca.md`.
- No default values on domain or persisted fields. No back-compat code.
- `FlowControl` and `WorkspaceWrite` stay method parameters, never fields.
- Comments state present facts, never history. Don't cite this plan in code.
- Only `OpenReason.describe` words a reason. Tests compare the case, except where a test checks rendering.
- ADR 0022 changes are new `Amendment (2026-12-23)` paragraphs. Leave older ones alone.

Test commands:

- Review suites: `sbt "flow/testOnly orca.review.* orca.pr.*"`
- Before each commit: `sbt "scalafmtAll ; test"`, then `sbt doc` with no `Couldn't resolve a member` warning
- Docs: `sphinx-build -W --keep-going -b html docs docs/_build/html`

Test files: `RAF` = `flow/src/test/scala/orca/review/ReviewAndFixTest.scala`, `RTF` = `ReviewThenFixTest.scala`, `IFT` = `IdentifiedFindingTest.scala`, all in one directory. Line numbers are as of `d042b0d2`.

## Review Focus

- Lint words the same failure differently each round: one open finding, not several (task 1).
- A reviewer's finding and a gate's share a title and place across two prior reviews: a passing gate clears only its own (task 1).
- A finding the fixer forgot is reported again and then fixed: it leaves the record (task 2).
- `reviewThenFix` re-runs only the gates: it must not print "reviewer selection returned no reviewers this round" (task 3).
- `reviewThenFix` ends with a gate failing after the fixer reported no fix: the warning still prints (task 3).

---

### Task 1: A gate's run replaces its earlier findings

**Files:**
- Modify: `flow/src/main/scala/orca/review/`: `OpenFinding.scala`, `IdentifiedFinding.scala`, `FixOutcome.scala`, `ReviewLoop.scala`, `ReviewOnce.scala`, `RejectedFinding.scala`
- Modify: every test that builds an `OpenFinding` (`git grep -n "OpenFinding(" -- '*/src/test'`)
- Test: `RAF`, `RTF`, `IFT`, `ReviewCheckTest.scala`
- Docs: `adr/0022-review-rework.md`, `docs/authoring/gates-and-checks.md:51-55`, `docs/authoring/review.md:83-113`, `docs/api/data-structures.md:97-115`, `docs/glossary/developers.md:21-25`, `AGENTS.md` ("not a problem")

**Interfaces — produces:**
- `IdentifiedFinding(id: FindingId, gate: Option[GateSource], finding: ReviewFinding)`; `FindingOrigin` is deleted
- `OpenFinding(id, title, reason, location, gate: Option[GateSource])`
- `OpenReason.StillFailing` (no fields), `OpenReason.NotAProblemButFailing(text: String)`
- `IdentifiedFinding.reported(counter, gate: Option[GateSource], recorded, findings)`
- `IdentifiedFinding.mergeById(findings: List[IdentifiedFinding]): List[IdentifiedFinding]`, replacing `identify`
- `RecordedFindings.withoutGates(gates: Set[GateSource]): RecordedFindings`

- [ ] **Step 1: Write the failing tests.** They compile against today's code.

In `RTF`:

```scala
test("a lint finding the fixer declined is gone once lint passes"):
  val result = lintPass(
    lintReports = List(List(titledAt("typo", 4)), Nil),
    fixTurns = List(
      noVerdicts.copy(fixed = List("a"), declined = List("typo" -> "no access"))
    )
  )
  assertEquals(result.openFindings, Nil)
```

In `RAF`, two tests:
- `"a check's finding the fixer declined is gone once the check passes"`: reviewer reports `real bug`, then nothing; check `bench` reports `nit`, then nothing; fixer replies `fixed = List("real bug"), declined = List("nit" -> "no access")`. Assert `result.openFindings == Nil`.
- `"a check failure reworded each round is one open finding"`: reviewer reports `real bug`, then nothing; check reports `too slow`, then `slower than the budget`; fixer fixes `real bug` and declines `too slow`, then declines `slower than the budget` with `"no access"`. Assert `result.openFindings.map(f => (f.title, f.reason)) == List((Title("slower than the budget"), OpenReason.Declined("no access")))`.

- [ ] **Step 2: Run them.** `sbt "flow/testOnly orca.review.ReviewThenFixTest orca.review.ReviewAndFixTest"`. Expected: the three new tests fail because the first declined finding is still open.

- [ ] **Step 3: Change the types** as listed under Interfaces.
  - `OpenFinding.custom` passes `gate = None`. `IdentifiedFinding.open` passes its own `gate`.
  - `StillFailing.describe` is `"still failing after the fix turn"`. `NotAProblemButFailing(text).describe` is `s"still failing; the fixer judged it not a problem: $text"`.
  - `OpenFinding.reasonLine` puts the gate first: `"lint: still failing after the fix turn"`. Without a gate it is unchanged.

- [ ] **Step 4: Replace instead of matching.**
  - Delete `repeatedByGate`, `RejectedFinding.defect` and `ReviewFinding.defect`. `mergeById` keeps the first copy of an id as the lead and appends the others' text as `merged` does now.
  - `seeds` groups by `(defect, gate)`, not `defect`.
  - `ReviewFixLoop` gets `private val gates: Set[GateSource]`: lint when `lintGate` is defined, plus one `Check(name)` per check. `drive` applies `withoutGates(gates)` at the top of each round, and uses the result for the reviewers, the arbiter and every exit.
  - Delete `RoundOutcome.clearedGateFailure` and the title branch of `standingRejections`.
  - In `ReconciledFixOutcome`, a rejected gate finding counts in `refusedOpen` as `NotAProblemButFailing`, not in `resolved` or `rejections`. `exitHalted` then needs no gate case. `announceFixTurn` still counts it under "not a problem".

- [ ] **Step 5: Simplify the re-check.** `recheckAfterFix` returns the `List[IdentifiedFinding]` that still fails; delete `RecheckOutcome` and `identifiedGated`. The record it leaves is the fix turn's record `withoutGates(gates)` plus those findings as `StillFailing`.

- [ ] **Step 6: Update the existing tests.**

| Test | Change |
|---|---|
| `IFT` 134, 161, 171, 180, 190, 199, 305, 316, 327, 338 | delete: gate matching |
| `ReviewCheckTest` 138 | delete: a gate's finding is never in `notAProblem` |
| `RAF` 1414 | seed `seededLintFailure` with `reason = OpenReason.Declined("not mine")`; same assertion |
| `RAF` 1459 | seed with `gate = Some(GateSource.Check("bench"))` |
| `RAF` 1570 | rename to `"a seeded lint failure lint reports again gets a new id"`; expect `F2` |
| `RAF` 1584 | rename to `"a seeded check failure stays when only lint runs"`; seed has `gate = Some(GateSource.Check("bench"))` |
| `RTF` 636 | rename to `"only what the re-check still reports stays open"`; expect `(List(StillFailing), Nil)` |
| `RTF` 677 | rename to `"a failure rejected twice is gone once lint passes"`; expect `openFindings` and `notAProblem` both `Nil` |
| `RTF` 739 | expect `F3`: each run numbers its findings |
| `RTF` 750 | rename to `"the last re-check decides what stays open"`; expect `(List(StillFailing), Nil)` |

  `RAF`'s `seededLintFailure` gets `gate = Some(GateSource.Lint)`. Other tests change only in constructor arguments and in the gate name before a rendered reason. Anything else that fails is a regression.

- [ ] **Step 7: Add three tests.**
  - `IFT`, `"a reviewer's and a gate's finding of one defect stay two seeds"`: two prior reviews, same title and location, `gate = None` and `gate = Some(GateSource.Lint)`. Assert `seeds.open.map(_.gate) == List(None, Some(GateSource.Lint))`.
  - `RAF`, `"reviewers aren't shown a finding of a gate that runs again"`: check reports `nit` and the fixer declines it while fixing the reviewer's `real bug`. Assert the reviewer's second prompt doesn't contain `nit`.
  - `ReviewFormattingTest`, `"an open gate finding names its gate"`: assert the block contains `lint: ` followed by the reason.

- [ ] **Step 8: Run the review suites.** Expected: all pass.

- [ ] **Step 9: Update the docs.** The ADR amendment says: a gate's run replaces what it reported before, since it can't name an entry it repeats; this replaces title matching for gates (2026-12-18, 2026-12-23). In `gates-and-checks.md`, remove the advice to keep titles stable. In `review.md`, a follow-up is matched only when a reviewer reports it again.

- [ ] **Step 10: Run the pre-commit commands.** Expected: green.

---

### Task 2: A finding the fixer doesn't mention stays open

**Files:**
- Modify: `OpenFinding.scala`, `FixOutcome.scala`, `ReviewLoop.scala`, `ReviewLoopPrompts.scala` (all in `flow/src/main/scala/orca/review/`)
- Test: `RAF`, `RTF`, and tests that use `OpenReason.NoFixes` (`git grep -n NoFixes`)
- Docs: `adr/0022-review-rework.md`, `docs/authoring/review.md`, `docs/api/data-structures.md`

**Interfaces — produces:** `OpenReason.NoFixes` is deleted. `ReconciledFixOutcome.stillOpen: List[OpenFinding]` takes no argument and records unmentioned findings as `Unaccounted`.

- [ ] **Step 1: Change two tests and add one, in `RAF`.**
  - Line 2460: rename to `"a finding the fixer skipped stays open when the loop goes on"`; assert `result.openFindings.map(f => (f.title, f.reason)) == List((Title("real bug"), OpenReason.Unaccounted))`.
  - Line 2172: rename to `"a disputed rejection the fixer ignores is open"`; assert `(result.openFindings.map(f => (f.id, f.reason)), result.notAProblem) == (List((FindingId("F1"), OpenReason.Unaccounted)), Nil)`.
  - Add `"a skipped finding reported again and fixed leaves the record"`: the reviewer reports `nit` and `real bug`, then `real bug` with `reopens = Some(FindingId("F2"))`, then nothing. The fixer replies `onlyNitRejected`, then `fixed = List("real bug")`. Assert `result.openFindings == Nil`.

- [ ] **Step 2: Run `RAF`.** Expected: the two changed tests fail, because the skipped finding is dropped and the ignored dispute stays rejected. The added one passes already; it guards step 3.

- [ ] **Step 3: Implement.** Both continue paths in `drive` record `outcome.stillOpen` instead of `outcome.refusedOpen`. `nowRejected` becomes `standingRejections(rejected, findings) ++ outcome.rejections`; delete its `unaccounted` special case. Replace `NoFixes` with `Unaccounted` everywhere.

- [ ] **Step 4: Fit the reviewer prompt.** `otherOpenFindingsPart` ends: "If you still think one is real, report it again and set `reopens` to its id (the text in its brackets). If the reason argues against the finding, say why it is wrong." Update `ReviewLoopPromptsTest` where it quotes the old sentence.

- [ ] **Step 5: Run the review suites.** Expected: all pass. A changed expectation is right only if it shows an unmentioned finding as open.

- [ ] **Step 6: Update the docs.** The ADR amendment says: a finding the fixer doesn't mention stays open whether or not the loop goes on, because dropping it relied on a reviewer reporting it again. Remove the matching "is not kept when the loop reviews again" sentence from `review.md`.

- [ ] **Step 7: Run the pre-commit commands.** Expected: green.

---

### Task 3: `reviewThenFix` runs through the loop

**Files:**
- Modify: `ReviewLoop.scala`, `OpenFinding.scala` (in `flow/src/main/scala/orca/review/`)
- Test: `RTF`, `ReviewCheckTest.scala`
- Docs: `adr/0022-review-rework.md`, `docs/authoring/review.md`, `docs/api/data-structures.md`, `AGENTS.md` ("open finding")

**Interfaces — produces:**
- `LoopShape.maxFixTurns: Int` and `LoopShape.reviewersRunIn(round: Int): Boolean`, as in the spec
- `OpenReason.StillFailing` is deleted. `CapReached(max).describe` is `s"still reported after $max fix turns"`, with `fix turn` when `max` is 1

- [ ] **Step 1: Update the tests in `RTF`.** Reasons are for the lint finding:

| Line | Expected |
|---|---|
| 304, 782 | `CapReached(2)`; 304's warning text is unchanged |
| 368 | `Unaccounted` |
| 636 | `(List(Unaccounted), Nil)` |
| 677 | rename to `"a failure rejected on both fix turns keeps the last reason"`; `openFindings` reasons `List(NotAProblemButFailing("still a false alarm"))`, `notAProblem` `Nil` |
| 696 | `Unaccounted`, at line 11 |
| 726 | `NotAProblemButFailing("a false alarm")` |
| 739 | `F2`, with `Declined("no access")` |
| 750 | rename to `"a second fix turn that fixes nothing ends the pass"`; reasons `List(NotAProblemButFailing("intended"), NotAProblemButFailing("a style choice"))`, `notAProblem` `Nil` |

  `ReviewCheckTest` 200: same ids and order, both `CapReached(2)`.

- [ ] **Step 2: Add two tests to `RTF`.**
  - `"re-running the gates doesn't report an empty reviewer selection"`: one reviewer finding, fixed, then lint clean. Assert no message equals `reviewer selection returned no reviewers this round`.
  - `"a pass that ends with lint failing warns, even when nothing was fixed"`: the setup of 368. Assert a message starts with `warning: still failing after the fix turn: lint —`.

- [ ] **Step 3: Run both suites.** Expected: the changed expectations fail.

- [ ] **Step 4: Implement.**
  - `drive` uses the spec's `again` rule and `shape.maxFixTurns` for both shapes.
  - Format once before the loop and after every fix turn; `evaluate` no longer formats.
  - Selection moves to `activeReviewers(shape, round, select, history): List[RosterEntry]`. It returns `Nil`, silently, when `reviewersRunIn(round)` is false. Otherwise it selects, removes duplicates, and prints the empty-selection message.
  - `announceFixTurn` promises another review only when reviewers run in the next round.
  - Headlines: a single pass that ends clean after round 1, or at the cap, prints `SinglePassMessage`. Others keep today's headline.
  - Any single pass that ends with an open gate finding first prints today's warning, naming those gates.
  - Delete `AfterFixTurn`, `LoopShape.afterFix`, `exitUnreviewed`, `recheckAfterFix`, `stillFailingAfter`, `recheck` and `Recheck`.

- [ ] **Step 5: Run the review suites.** Expected: all pass, including `RTF` 222 (two format runs), 251 (one lint fix turn) and `RAF` 3182 (two format runs).

- [ ] **Step 6: Update the docs.** The ADR amendment says: a single pass is the loop with reviewers in round 1 only and at most two fix turns; a second fix turn that reports no fix ends it without another gate run. Rewrite `reviewThenFix`'s scaladoc to that rule, and drop `review.md`'s pointers to the scaladoc for "the exact contract" and "the full rule".

- [ ] **Step 7: Run the pre-commit commands.** Expected: green.

---

### Task 4: One record, one place that applies verdicts

Behaviour doesn't change. In existing loop tests, only the order of entries in a list may change.

**Files:**
- Create: `flow/src/main/scala/orca/review/RecordedFindings.scala` (moved from `IdentifiedFinding.scala`, with `seeds`), `flow/src/main/scala/orca/review/Decision.scala`
- Modify: `FixOutcome.scala`, `ScopeArbiter.scala`, `ReviewLoop.scala`
- Test: create `RecordedFindingsTest.scala` and `AnswersTest.scala`; rewrite `FixOutcomeReconcileTest.scala` and `ScopeVerdictsTest.scala` onto the new types

**Interfaces — produces:**

```scala
// Decision.scala
enum Verdict                       // cases as in the spec
case class Decision(finding: IdentifiedFinding, verdict: Verdict):
  def isFix: Boolean
  def rejectsReviewerFinding: Boolean  // NotAProblem, and no gate

/** An agent's reply, resolved against the findings it was handed. */
case class Answers[V](
    answered: List[(IdentifiedFinding, V)],
    unanswered: List[IdentifiedFinding],
    unknownIds: List[FindingId])
object Answers:
  /** `claims` in order of precedence: the first for an id wins. */
  def resolve[V](handed: List[IdentifiedFinding], claims: List[(FindingId, V)]): Answers[V]

// FixOutcome.scala
def decide(handed: List[IdentifiedFinding], reply: FixOutcome): (List[Decision], List[FindingId])

// ScopeArbiter.scala
case class ScopeVerdicts(
    fixNow: List[IdentifiedFinding], decisions: List[Decision],
    unruled: List[String], unknownIds: List[FindingId])

// ReviewLoop.scala
case class Triaged(fixNow: List[IdentifiedFinding], decisions: List[Decision])
enum Exit:
  case Clean(round: Int)
  case Cap
  case Halted(nothingHanded: Boolean)
```

All are `private[review]` or narrower. `RecordedFindings` gets `settle` and `leaveOpen` as in the spec. `ReviewLoopState` is renamed `ReviewerState`.

- [ ] **Step 1: Write `RecordedFindingsTest`,** one test per cell of the spec's `settle` table, plus:
  - `"a verdict on an open finding replaces its entry in place"`
  - `"a rejected finding left open leaves the rejected list"`
  - `"an open finding rejected leaves the open list"`
  - `"leaving a rejected finding open at the cap moves it"`

- [ ] **Step 2: Write `AnswersTest`:** the first claim for an id wins; a finding with no claim is unanswered; an id not handed out is unknown, and listed once when repeated.

- [ ] **Step 3: Run them.** Expected: they don't compile.

- [ ] **Step 4: Implement the types.** Precedence is unchanged: fixed, declined, not a problem for the fixer; fix now, follow-up, drop for the arbiter. `ScopeVerdicts.summary` prints the same text.

- [ ] **Step 5: Run the new tests.** Expected: pass.

- [ ] **Step 6: Rewrite `drive` as the spec's loop, named `run`,** with one `exit(exit: Exit, shape: LoopShape, recorded: RecordedFindings): ReviewOutcome` that picks the headline and prints the closing block. Delete `ReconciledFixOutcome`, `NotAProblem`, `Claim`, `recordOpen`, `updateOpenFindings`, `standingRejections`, `exitHalted` and `exitWith`. `refreshedEntry` stays, private to `seeds`, its only remaining user.

- [ ] **Step 7: Run the review suites.** Expected: all pass.

- [ ] **Step 8: Run the pre-commit commands.** Expected: green.

---

### Task 5: Put the algorithm first

Moves and comments only. No test expectation changes.

**Files** (in `flow/src/main/scala/orca/review/`):

| File | Holds |
|---|---|
| `ReviewLoop.scala` | `ReviewFixLoop` with `run` as its first method, then `activeReviewers`, `triage`, `fix`, `exit`; `LoopShape`, `Exit`, `Triaged` below |
| `ReviewRound.scala` (new) | `class ReviewRound` with `run(active: List[RosterEntry], known: RecordedFindings, reviewers: ReviewerState)(using Host): RoundReport`; the checks, the fan-out, `ReviewerState`, `MaxConcurrentReviewTasks` |
| `ReviewAndFix.scala` (new) | `reviewAndFixLoop`, `reviewThenFix`, `ReviewLoopConfig`, `DefaultMaxFixTurns`, settings resolution |
| `ReviewFormatting.scala` | also the headlines and `announceFixTurn` |

- [ ] **Step 1: Move the code.** `ReviewRound.scala` takes both the `captureChecking` and `separationChecking` imports, the header comment that explains them, and the thunk list typed `List[() => AgentOutcome]`. Without them the file still compiles and the fork rule is no longer checked. `ReviewRound` takes no `FlowControl` or `WorkspaceWrite`.

- [ ] **Step 2: Check that the fork rule still holds.** Temporarily give `ReviewRound.run` a `(using ws: WorkspaceWrite)` and call `ws.check("probe")` inside a reviewer thunk. Run `sbt flow/compile`. Expected: `Separation failure`. Remove the probe.

- [ ] **Step 3: State each rule once.** `RecordedFindings.settle` owns what a verdict does, `LoopShape` when a review stops, and the entry points what a caller gets back. Delete copies of those rules elsewhere in the package.

- [ ] **Step 4: Update references.** `AGENTS.md:182` names `ReviewRound` instead of `ReviewLoop`. Fix what `git grep -nE "ReviewLoop.scala|ReviewFixLoop"` finds outside dated records.

- [ ] **Step 5: Run the pre-commit commands,** then `sbt "flow/testOnly orca.CcNegativeCompileTest"`. Expected: green.

- [ ] **Step 6: Compile the built-in flows.** `sbt shutdown`, then `ORCA_INTEGRATION=1 sbt "publishLocal ; shell/testOnly *BuiltInFlowsCompileTest"`. Expected: pass.

- [ ] **Step 7: Ask the maintainer whether to run `implement` once on a scratch project** (CONTRIBUTING.md has the recipe; it spends tokens). Check that the output shows the rounds, the fix-turn counts and the closing block.
