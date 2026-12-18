# Review refusal statuses

Status: proposal · Date: 2026-12-17

## Status quo

- Each finding has a `FindingId`, stable across a loop's rounds: `R{round}.{key}`
  for one first reported in a round, `S{n}` for a seed (another review's open
  finding handed in through `priorOpenFindings`), `C:…` for a flow's own.
- The fixer answers each finding with `fixed` or `declined` + a reason
  (`FixOutcome`). `FixOutcome.reconcile` maps its echoes back to ids.
- The loop keeps one open set: seeds plus declines, minus whatever a later fix
  turn fixed (`carryPastFixes`). Every round, every reviewer is shown the whole
  set — id, title, location, reason — as "a record, not a ruling", and told to
  set `reopens` to the id when it reports one again. A re-report without
  `reopens` still matches the sole open entry with that title in that file.
- A re-report goes back to the fixer. Not re-reporting changes nothing: the
  entry stays open until the run ends, then lands in the PR's "Open review
  findings".
- The loop halts when a fix turn fixes nothing, and at `maxFixTurns`. A single
  pass (`reviewThenFix`) has no second round; what it leaves open seeds the
  final loop.

So a false positive the fixer declines, and no reviewer defends, still ends up in
the PR as open.

## Design

### Fixer verdicts

`FixOutcome(fixed, declined, outOfScope, notAProblem)`; the last three are
`List[DeclinedFinding]` (title + reason, same wire shape as today).

- **declined** — real and in scope, but not fixed here (environment, access,
  tried and failed). Stays open, as today.
- **out of scope** — real, but outside what the user asked for in this run. A
  follow-up.
- **not a problem** — the finding is wrong: a false positive, already handled,
  or in conflict with another finding the fixer took (say which).

For the always-report categories, "the plan chose this" is not enough for any
refusal (ADR 0022 part 3), and they cannot be out of scope.

Reconcile precedence: fixed > declined > out of scope > not a problem — the
verdict that keeps a finding most visible wins.

`FixRequest` gains `userRequest` (already in `ReviewLoopConfig`): fixer sessions
are seeded with the plan brief, which leaves out the user's request
(`planning.md:20`), so without it "out of scope" is a guess.

### Back to the reviewers

A not-a-problem finding leaves the open set at once; nothing tracks it.
Reviewers are shown a list of them (title, location, the fixer's reason), next
to the open set block: "the fixer judged these not a problem. If you think one
is real, report it again as a new finding and say why the reason is wrong." A
re-report is an ordinary new finding with a new id; no `reopens`, no
adjudication step, no dismissed or disputed state.

Out-of-scope findings keep today's declined mechanics: they stay in the open
set, shown under "recorded as follow-ups for the user — report one again, with
`reopens`, only if it belongs to this change". The id link matters here and
not for not-a-problem: a follow-up a reviewer re-reports and the fixer then
fixes must leave the PR, and `carryPastFixes` drops it by id.

### Loop control

- `Converge` continues after a fix turn when something was fixed, or when a
  finding a reviewer reported was rejected as not a problem — otherwise a
  rejection-only turn halts the loop and no reviewer sees the rejection. Lint
  and check rejections don't count: lint is re-summarised in a fresh chat after
  every report (`Lint.scala:97-103`), so it would re-report a rejected finding
  every round and run the loop to the cap. `announceFixTurn`'s "reviewing again"
  covers the new case.
- A persistent disagreement (reviewer re-reports, fixer rejects, repeat) runs
  until the cap. Its re-report in the review-only round after the last fix turn
  is recorded `CapReached` and reaches the PR. That is the re-litigation cost
  ADR 0022 accepted ("no damping rule"); the fixer's reason is lost from the
  entry.
- `SinglePass` keeps its control flow. Its not-a-problem findings are handed to
  the final loop so its reviewers see the list from round one (see
  `OpenFindings` below).

### `OpenReason` and `OpenFindings`

`OpenReason`: keep `Declined`, add `OutOfScope(reason)`.

`OpenFindings` gains `notAProblem: List[RejectedFinding]` (title, location,
reason). They are resolved, so they are not open findings and not an
`OpenReason`; the separate list keeps the "open finding" definition intact. A
flow passes them on to the final loop next to `priorOpenFindings`.

`OpenFindings` is the result of the Task, Epic and Final review stages, so it is
in the progress log: in-flight runs won't resume across the change. 0.x allows
that.

### Output

- PR body: "Open review findings" (everything except `OutOfScope`) and a new
  "Follow-ups" section (`OutOfScope`), partitioned at render. `notAProblem`
  never reaches the PR.
- Exit block: the same, plus "Rejected as not a problem (N)".
- Fix-turn line: "Fixed N, declined N, out of scope N, not a problem N".

### Prompts (ADR 0010)

`fix.md` (the three refusals), `fix-reply.md` (four lists), `openFindingsBlock`
(the sections above). `ReviewLoopPrompts.Fix` stays the override seam.

### Docs and vocabulary

- AGENTS.md "Review vocabulary": add **out of scope** / **follow-up** and **not
  a problem**; note that follow-ups are open findings in their own PR section.
  Condensed line in `.orca/reviewers/orca.md`.
- Scaladoc: `OpenReason` ("nothing but `Declined` takes its words from a
  model"), `reviewAndFixLoop`, `ReconciledFixOutcome`, `bodyWithOpenFindings`.
- `docs/authoring/review.md`, `docs/api/data-structures.md`,
  `docs/authoring/pull-requests.md`, both glossaries.
- Schema parity entries for `FixOutcome` and `OpenReason`.
- ADR 0022 amendment: a not-a-problem finding is resolved unless a reviewer
  reports it again; a rejection-only fix turn no longer halts the loop.

## Risks (honest misclassification)

- Fixer rejects a real defect and no reviewer re-reports it: it is dropped from
  the PR, visible only in the run output. Most likely for per-task rejections,
  seen in the final loop by reviewers that did not report them. Accepted for
  simplicity.
- Fixer marks an in-scope defect out of scope: it still reaches the PR, as a
  follow-up, and a reviewer can re-report it.
- A follow-up a later task did anyway stays in the PR: nothing closes a
  follow-up.
- Follow-ups duplicate across per-task passes: `reviewThenFix` starts with an
  empty open set, and seeds merge only on identical title + location.

## Critique and response

An independent agent reviewed the first draft against the code. Adopted: only
reviewer-reported rejections keep the loop alive (lint would run it to the cap);
`userRequest` in `FixRequest`; keep `declined` for "real but couldn't fix"
instead of a new status; `recheckAfterFix` overwriting single-pass lint
rejections; the progress-log shape change; scaladoc, parity tests and the halt
argument in ADR 0022.

Not adopted: an explicit `withdrawn` field so silence doesn't count as agreement.
The critique is right that silence is weak evidence, especially for seeds, but it
adds a channel; the maintainer chose to show rejections and let a reviewer
report them again as new findings (see Risks). Its point that adjudication had
no place on the exit paths no longer applies: there is no adjudication.

Also not adopted: a render-only change — it still shows a false
positive in the PR.

## Decided

- Not-a-problem findings are not tracked: reviewers see a list of them, and a
  re-report is a new finding.
- Only out-of-scope findings reach the PR, as follow-ups; not-a-problem
  findings stay in the run output.
- One change, no phases.
