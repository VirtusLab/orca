# 0022. Review rework

Status: Accepted · Date: 2026-08-26
Related: [ADR 0011](0011-reviewer-roster.md) (reviewer roster, picker and
per-round narrowing; its 2026-08-02 amendment bounds the change set to the
enclosing stage — part 2 below is a deliberate exception),
[ADR 0018](0018-stage-bound-flow-runtime.md) (stage-bound runtime and its
progress log, which records a per-stage base commit — `stageBaseCommit`; part 2
adds a run-level record of the commit the run started at, and that, not the
per-stage one, is what the final review stage reads),
[ADR 0010](0010-prompts-and-helpers-convention.md) (where the prompt resources
parts 1 and 3 rewrite live).

## Context

A post-mortem of an `implement.sc` run found the review loop missing defects
that were plainly in the diff. Four causes, none of them the reviewers being
unable to see the problem:

- **Findings silently dropped.** The confidence gate held back anything under a
  per-severity bar. A reviewer that hedged a real defect had it filtered out
  before the fixer ever saw it.
- **Deference to the plan.** Reviewers treated a planned decision as settled and
  declined to report against it, including where the consequence was severe.
- **Cross-task interactions never reviewed.** Review is per task, over the
  change set that task's stage produced, so nothing ever looked at how the tasks
  combined.
- **Relevant reviewers never selected.** The picker had only prose descriptions
  to match against, so reviewers that should have run on a given diff did not.

## Decision

Four parts, one PR each. This is the one ADR for the whole rework; later PRs
amend it only where they deviate from what is written here.

### 1. Remove confidence (this PR)

Confidence scores and the per-severity gate are gone. In their place:

- A reviewer reports a finding **only when it believes it should be fixed**. No
  hedges, no unverified hunches, no style opinions. Fix cost is not a reason to
  withhold a verified finding.
- **Every reported finding reaches the fixer.** Nothing filters between the two.
- A decline carries a **reason**, is **shown to later rounds** — where a
  reviewer may re-report it with a rebuttal — and is **reported at exit** in the
  returned `ReviewOutcome`. Nothing is silently dropped.
- **Severity stays**, for ordering and labels only. It no longer gates anything.
- **Narrowing keys on what a reviewer actually reported**, so a reviewer retires
  only on genuine silence rather than on having had its findings filtered out.

> **Amendment (2026-09-23).** Open findings merge by a loop-minted `FindingId`,
> not by title. Keyed by title, two different defects sharing one merged into a
> single entry, dropping one's reason and location; and a reworded re-report of
> a declined finding, once fixed, left the stale decline in the record. Later
> rounds' reviewers see each entry's id and name it in `reopens` when they
> report it again; a re-report without one still matches the sole open entry
> with its title in the same file.

> **Amendment (2026-08-27).** Severity does not stay: `Severity` and
> `ReviewIssue.severity` are removed. Across 205 findings in six runs the label
> produced zero Critical and 80% Info, and the fixer declined none of the 64
> findings it received — so it never informed a decision. It follows confidence
> out for the same reason: a self-assessed label tracks the model's mood, not
> the defect. Both places it appeared change: in the exit block naming what is
> still open the label gives way to the finding's `file:line`, so a reader can
> find the code again; in `review.sc`'s report the per-severity sections become
> one flat list, in the order the reviewers reported.

Explicitly **no damping rule** for repeated declines. The round cap and the
zero-fixed halt already bound re-litigation; a damping rule would reintroduce
silent dropping to solve a cost problem we have not measured. Revisit if real
runs show the token waste.

> **Amendment (2026-12-17).** The fixer refuses a finding with one of three
> verdicts, each with a reason: declined (real and in scope, but not fixable
> here), out of scope (real, but outside the user's request) and not a problem
> (the finding is wrong). Declined and out-of-scope findings stay open; an
> out-of-scope one reaches the PR as a follow-up, in its own section. A
> not-a-problem finding is resolved unless a reviewer reports it again: it
> leaves the open set, is listed for later reviewers without an id and never
> reaches the PR. A re-report is a new finding, or reuses the id of a separate
> open entry or follow-up for the same defect. A fix turn that fixes nothing no
> longer always halts: a converging loop (`reviewAndFixLoop`) reviews again when
> the turn rejected a reviewer's finding as not a problem, so the reviewers see
> the rejection; a single pass still stops. Rejections of what only the lint
> gate or a check reported don't by themselves trigger another round — lint is
> summarised afresh every round, and a check repeats its failure on unchanged
> code, so either would report them again. A persistent disagreement is bounded by the round cap
> alone, and its last re-report is recorded as `CapReached`.
> `LoopShape.afterFix` owns the rule.

> **Amendment (2026-12-18).** A reviewer's finding takes an open entry's id
> without `reopens` only when it is the same defect (title and location); a
> report at another location needs `reopens`. This narrows the same-file title
> fallback of the 2026-09-23 amendment for reviewers: with rejected findings
> re-reported as new, that fallback let a re-report take the id of an
> unrelated follow-up with the same title, and a fix to the re-report then
> dropped the follow-up. A finding of the lint gate or a check keeps the
> fallback: it doesn't set `reopens`, so without it a gate's report whose line a
> fix moved would never match its open entry. Findings of different defects
> claiming one entry still contest it, so neither takes it by title.
> A rejected gate finding stays open, with the fixer's reason, until a later
> gate run clears it: on a fix turn that ends the review, no gate runs after
> it. A follow-up keeps its reason until the fixer judges it again: reaching
> the cap, a halt or a still-failing gate leaves it a follow-up.
> `IdentifiedFinding.identify`, `ReviewFixLoop.drive` and `recordOpen` own the
> rules.

> **Amendment (2026-12-21).** The fixer is not shown the user's request, and its
> out-of-scope verdict is a proposal. After a fix turn with any, one read-only
> call to a scope arbiter (`scopeArbiter`, the flow's `reviewAgent` by default)
> rules on all of them, given the user's request, the task, the run's change
> set, each finding and the fixer's reason. A finding it confirms becomes a
> follow-up with its reason; one it rules in scope goes straight back to the
> fixer in the same session, within the same fix turn, which then may only fix,
> decline or reject it — an out-of-scope answer there counts as declined. A
> follow-up is final: reviewers are told not to report it again, and a later
> finding identified to one is dropped before the fixer sees it. This replaces
> the 2026-12-17 rules that a re-report could reuse a follow-up's id and that a
> reviewer re-reports a follow-up with a reason for the fixer to revisit (part
> 3), and the 2026-12-18 rule that a follow-up keeps its reason only until the
> fixer judges it again. `ScopeArbiter.rule` and `ReviewFixLoop.fixTurn` own it.

> **Amendment (2026-12-22).** The scope arbiter triages before the fix turn,
> not after it, and only a round's new reviewer findings: a gate's findings and
> re-reports of open entries skip it. It rules each one fix now, follow-up, or
> not a problem (closed: a duplicate, wrong, or not worth a follow-up); a finding
> it gives no ruling on goes to the fixer. The fixer has no out-of-scope verdict
> and nothing is sent back to it: it answers fixed, declined or not a problem.
> The arbiter first describes the project and its users, then judges as the
> project's maintainer. That short role framing replaces lists of scope rules:
> the lists were applied literally, and each clause added to fix one case made
> a new failure (the cases are in `evals/review-scope/`). The default arbiter is
> `planningAgent`: triage is a scope decision, and the reviewer role reports
> problems. Its turn keeps the agent's own cost role (`planning` for the
> default planning agent) and shows as `scope-arbiter` in per-agent costs. The
> plan-choice rule (part 3) lives only in the reviewer prompts.
> `ScopeArbiter.rule` and `ReviewFixLoop.fixTurn` own it.

> **Amendment (2026-12-22).** The arbiter is also shown the findings rejected so
> far, with their reasons. A reviewer may dispute a rejection, but the arbiter
> starts a fresh session each round: in an eval run it judged each re-report as
> new, and once ruled differently without saying why.

> **Amendment (2026-12-23).** A finding has one id, `F<n>`, counted across the
> whole run; there is no separate per-round key. The screen, the arbiter, the
> fixer and the reviewers all use it. Before, each review numbered from the
> start, so one run could show two findings under one id (#323). The count lives
> in the run's event log, not the progress log: a failed stage's reset would
> undo it there, while the coder's conversation still remembers the ids. If the
> event log is lost, the count restarts, and a review skips past the ids of the
> findings it is seeded with. Numbers follow the order in which reviewers
> finish. A lint or check failure seen before may be shown under a new number
> until the round is matched against the open findings; it is then handled under
> its original id. Two reviewers can name one open finding in the same round;
> their reports are merged into one entry, the second's text added to the
> first's description, so each id reaches the fixer once. A reviewer's finding
> is never matched by title; the arbiter closes duplicates. Lint's and checks'
> still are, since those aren't shown the open findings and so can't name one.
> Rejected: a random prefix per review, which agents can drop or miscopy; a
> counter per reviewer with a one-letter prefix, since several reviewers share a
> first letter.
>
> **Amendment (2026-12-23).** The fixer and the arbiter reply with ids only.
> Matching a reply by title guessed when titles were reworded or shared; an id
> that was not handed out is now reported and its finding counts as not
> reported on. The fixer no longer says which alternative of a suggestion it
> took: nothing read it. A rejected finding keeps its id, so a reviewer disputes
> it through `reopens`, and the verdict on the re-report replaces the rejection
> by id. A lint or check failure is matched by title and location against the
> rejected findings as well as the open ones, so a rejected failure that moved to
> another line is the same finding.

> **Amendment (2026-12-23).** Each time the lint gate or a check runs, what it
> reports replaces what it reported before. A gate isn't shown the recorded
> findings, so it can't name one it repeats, and matching by title left a
> declined failure open after the gate passed. Every gate runs in every round,
> so its open findings are dropped before the round, and reviewers aren't shown
> them. A failure that is still there gets a new id. An open finding names its
> gate, and a failure two gates report is two findings. A gate's finding the
> fixer rejects is always open, never in `notAProblem`. This replaces title
> matching for gates (the amendments of 2026-12-18 and 2026-12-23).
> `RecordedFindings.withoutGates` owns the rule. A seeded finding of a gate the
> loop doesn't run becomes a reviewer's once a reviewer reports it again,
> keeping its id: the reviewer vouches for it, and that gate won't run.

> **Amendment (2026-12-23).** A finding the fixer doesn't mention stays open,
> whether or not the loop goes on. Dropping it relied on a reviewer reporting it
> again. So the PR may list a finding that was fixed without the fixer saying
> so. A re-reported finding the fixer doesn't mention loses its earlier reason,
> and a disputed rejection it doesn't mention becomes open.

> **Amendment (2026-12-23).** A single pass (`reviewThenFix`) is the same loop as
> `reviewAndFixLoop`, with reviewers in round 1 only and at most two fix turns.
> Its own re-check of the gates was a second fix loop with different rules. A
> second fix turn that reports no fix ends the pass without another gate run, so
> a gate's finding keeps the fixer's reason. What the last gate run still reports
> is `CapReached`; there is no separate reason for a gate. `LoopShape` and
> `ReviewFixLoop.run` own the rule, in place of `LoopShape.afterFix` (the
> amendment of 2026-12-17).

No existing ADR specified the gate, so part 1 amends nothing.

### 2. Review shape: one pass per task, one verification pass per run

Per-task review becomes a **single pass** (`reviewThenFix`): reviewers once,
fixer once, no re-review. A "fixed" claim is trusted at task level.

Verification moves to a **final whole-branch stage** after all tasks, running
the multi-round review-and-fix loop over everything changed since the run
started — base is the commit the run started at, recorded in the progress log at
setup as a run-level baseline, not a stage's own `stageBaseCommit`. Capped at 5
rounds. The five task-based flows adopt it, before PR-opening where
applicable; `simple.sc` and `review.sc` are unchanged.

> **Amendment (2026-08-26, on implementing part 2).** The recorded baseline is
> not always usable: a log written before orca recorded one, a hand-edited
> value, or a commit that no longer sits behind HEAD after a rebase or in a
> fresh clone. Diffing against any of those reviews the wrong range, so the
> final stage then **skips**: it emits a step naming why and returns no
> findings, leaving the run otherwise untouched.

> **Amendment (2026-09-23).** A skip is recorded as `OpenFindings.skipped`, not
> as an open finding, and the PR body says the review did not run.

> **Amendment (2026-08-27).** The cap is **3 rounds**, not 5. Removing the
> confidence gate (part 1) widened what counts as a reviewer that reported
> something, so the per-round narrowing now retires far fewer reviewers. Five
> rounds over a whole-run diff with little narrowing is the most expensive thing
> in a run, and the last rounds yield least.

> **Amendment (2026-09-12).** The cap is back to **5 rounds** for the built-in
> flows' whole-run final review. Nothing reviews after this loop, and what it
> leaves open is now listed in the PR body, so a round cut on cost is a finding
> the PR reports open instead.

This is a **deliberate exception** to ADR 0011's argument (amendment 2026-08-02,
[adr/0011:217](0011-reviewer-roster.md)) that "it is the stage, not the branch,
that bounds the change set". That argument holds for per-task review, and stands
— pulling every earlier task into one task's review is exactly the waste it
rules out. The final stage exists precisely to see what the per-stage bound
excludes: cross-task interactions, and the effect of a task's change on code
outside its own diff.

### 3. Anti-deference prompt rules

Reviewer prompts gain:

- A deliberate or planned decision is **evidence of intent, not of
  correctness**.
- Findings whose consequence is **user data loss, silent inversion of user
  intent, or a blocked/hung process** must **always** be reported by the
  reviewers whose scope covers them, at the severity the consequence deserves,
  even where the plan chose that behaviour.
- **Fix cost never lowers severity.**
- The fixer must **state which alternative it took**, and re-review verifies the
  chosen option resolves the concern.
- For the mandatory-report categories above, a decline justified only by "the
  plan chose this" is **insufficient**.

> **Amendment (2026-08-27).** With severity gone (see part 1's amendment), the
> two severity-worded rules above become: a finding in the mandatory categories
> **must always be reported**, and **fix cost is never a reason to withhold or
> soften a finding**. The intent is unchanged — only the vocabulary, since
> there is no longer a label to lower.
>
> **Amendment (2026-12-23).** The fixer no longer states which alternative it
> took (part 1's amendment of the same date); re-review reads it from the code.

> **Amendment (2026-12-17).** With three refusals (see part 1's amendment of
> the same date), the plan-choice rule covers every refusal of a
> mandatory-category finding, not only a decline, and such a finding can't be
> out of scope: it counts as within the request, so one the fixer can't fix is
> declined, with the actual blocker. Neither can a defect in code the run
> added or changed. A reviewer re-reports a follow-up only with a reason the
> recorded scope call is wrong; the fixer then revisits that call. The fixer's
> instruction is `flow/src/main/resources/orca/review/prompts/fix.md`.

> **Amendment (2026-12-22).** A mandatory-category finding is no longer within
> the request by category alone: it is judged against the request like any other
> finding. In live runs, a race the old code already had was reported as data
> loss in the new code, so the fixer had to fix it, and every finding against
> that fix was in scope too: a one-line command grew file locking, then Windows
> locks, FIFO checks and hard-link handling. Every finding was real; none was
> worth its cost to the request. Scope is now judged by the arbiter's
> maintainer framing, with no category or defect class exempt by rule (part 1's
> amendment of the same date). The plan-choice rule stands.

> **Amendment (2026-12-22).** The always-report rule is in the
> code-functionality and security briefs, not the shared review prompts. In the
> shared prompts it overrode each reviewer's own scope: in eval runs, up to five
> of six reviewers reported one data-loss defect.

### 4. Reviewer-picker inclusion checklists

Each built-in reviewer's description gains 2–4 concrete **"include when"**
clauses keyed on diff signals, so the picker matches checklists against the
changed files rather than interpreting prose. The picker states a brief
rationale for each exclusion.

## Tracked separately

Out of scope here, deliberately: a selection floor (a minimum set of reviewers
that always run), severity calibration, verifying task-level "fixed" claims, and
surfacing still-open findings in the PR body.

> **Amendment (2026-08-27).** Severity calibration is off this list: with
> `Severity` removed (part 1's amendment) there is no label to calibrate.
