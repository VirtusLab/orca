# Review and fix loops

`import orca.review.*` brings two review calls into scope. Both run reviewers
against a change, have the findings worth fixing now fixed in the coder's
session, and return the findings that are still open at the end. Each round can
also run format and lint gates and Scala checks alongside the reviewers; these
are described in [Gates and checks](gates-and-checks.md).

## The two calls

### `reviewThenFix`

`reviewThenFix(coderSession, reviewers, task, ...)` runs one review round,
followed by one fix turn if the review found anything. The reviewer findings are
not re-checked after the fix: the fixer's word is taken. If the fix turn reports
a fix, the lint gate and the checks are re-run over it, with one more fix turn
if they still fail. Reviewers are picked once, with
`ReviewerSelector.agentDriven`.

### `reviewAndFixLoop`

`reviewAndFixLoop(coderSession, reviewers, task, ..., maxFixTurns?)` reviews,
fixes and re-evaluates, until the reviewers come back clean, the fixer neither
fixes anything nor rejects a reviewer's finding as not a problem (the arbiter's
closures don't count), or
`maxFixTurns` fix turns have run. The default is 3, so up to four rounds.

### Parameters

Both calls take these parameters:

- `coderSession`: the `FlowSession` that applies the fixes
- `reviewers`: the roster, a `List[ReviewerAgent]`, see [Rosters](#rosters)
- `task`: a `Task(Title(...), description)` describing the change, see
  [Planning](planning.md)
- `userRequest`: the user's request, for when the prompt is only a pointer,
  such as an issue number; defaults to the run's prompt
- `scopeArbiter`: the agent that triages each round's new reviewer findings
  into fix now, follow-up or not a problem; defaults to the flow's
  `planningAgent`; its cost shows as `scope-arbiter` in per-agent costs, under
  that agent's own role, if it has one
- `formatCommands`, `lint`, `checks`: the gates and checks, see
  [Gates and checks](gates-and-checks.md)

`reviewAndFixLoop` also takes:

- `diff`: which change set the reviewers see, see
  [What reviewers see](#what-reviewers-see)
- `priorReviews`: earlier reviews' `ReviewOutcome`s, usually the per-task
  results. Their open findings and their not-a-problem findings are shown to
  the reviewers from round one; an open one recorded as failing lint or a check
  is dropped once a round runs every source it names and none reports it again
- `fixInstructions`: the fixer's prompt, see
  [Customising prompts](extending.md#customising-prompts)
- `scopeInstructions`: the scope arbiter's prompt
- `reviewerSelection`: how reviewers are picked each round, see
  [Selecting reviewers per round](#selecting-reviewers-per-round)

The built-in flows use `reviewThenFix` after each task, because the final
review sees that code again anyway. They end with a single `reviewAndFixLoop`
over the whole run, because nothing reviews the code after it. For example:

```scala
stage("Final review"):
  reviewAndFixLoop(
    coderSession = session,
    reviewers = allReviewers(reviewAgent),
    task = Task(Title("The whole planned change"), plan.brief),
    diff = ReviewDiff.WholeRun,
    maxFixTurns = 5
  )
```

## What comes back

Both calls return a [`ReviewOutcome`](../api/data-structures.md#review), the
review's result: its `openFindings` are every finding the review left open, each
with a reason. Before each fix turn, a scope arbiter (`scopeArbiter`, run
read-only) acting as the project's maintainer triages the round's new reviewer
findings: fix before merge, a [follow-up](../glossary/users.md#review) for
the backlog, or not a problem — a duplicate of another finding, wrong, or not
worth a follow-up. The fixer gets only the first, and answers each with one of
three verdicts: fixed, declined (real, but it can't fix it here) or not a problem
(wrong). A
finding stays open when the fixer declined it, when it is a follow-up, when
the fixer did not mention it on the fix turn that ended the review, when it was
reported in the final review-only round after `maxFixTurns` fix turns, or when
lint or a check still fails on it — also when the fixer rejected a lint or
check finding as not a problem on the fix turn that ended the review, since no
gate ran after it. In `reviewThenFix`, a fix turn scoped to
the gates can still resolve an entry the first fix turn left open; its scaladoc
has the exact contract. A finding the fixer did not mention is not
kept when the loop reviews again: a reviewer reports it again if it is still
real.

The arbiter gets the user's request, the task, the run's change set, the
follow-ups and open findings already recorded, the findings rejected as not a
problem, and the new findings. A reviewer can dispute a rejection by reporting
the finding again, and the arbiter weighs its argument against the reason. A
follow-up is an open finding, listed in its own section, with the
arbiter's reason. A follow-up is final: a later report
of it, by a reviewer or a gate, never reaches the fixer. Hand the result to the
PR step, which lists the entries in the PR body, see [Pull
requests](pull-requests.md). A flow can also add entries of its own with
`OpenFinding.custom`, see [Gates and checks](gates-and-checks.md).

The result's `notAProblem` lists the findings rejected as not a problem, by
the fixer or the arbiter, with their reasons: those in `priorReviews` plus the
loop's own, minus any reported again at the same title and location, which the
verdict on the re-report replaces. They are resolved, so they never
reach the PR body. In `reviewThenFix`, a
rejected finding that the lint gate or a check still reports after the re-run,
at the same title and location, is recorded as still failing instead; see its
scaladoc for the full rule.

## What reviewers see

Each reviewer receives the task and the change set.

- **The task.** The task's title and description, each under its own label,
  plus the user's request. Keeping them apart lets a reviewer report a finding
  against the planner's choice, and not only against the code. A flow with no
  planning stage passes its prompt as the title and an empty description.
- **The change set.** By default, everything the enclosing stage has produced
  since it began, whether or not the agent committed along the way. New,
  untracked files are included too, until the whole diff reaches 2 MiB; files
  past that point, and unreadable ones, are only named. It is re-sampled each
  round, so later rounds see the fixes. When the diff starts from a known
  commit, reviewers are told which, so they can read a file as it was before
  the change. Passing
  `diff = ReviewDiff.WholeRun` widens it to everything since the commit the
  run started from, which is what you want for a stage that follows the
  per-task work; reviewers are then told the change reaches back past the
  current stage, to that commit.
  Passing `diff = ReviewDiff.InFile(path, changedFiles)` points reviewers at
  a diff you already wrote to `path` (repo-relative), every round; they read
  it themselves. Reviewers are not told a base commit, and the picker sees
  `changedFiles`.

```{note}
`WholeRun` needs the commit the run started from. If the progress log has none
(because the run predates that record), or it was rebased away, the call emits
a step saying so and returns without reviewing.
```

Every finding reaches the fixer unfiltered, except a report of a recorded
follow-up and what the arbiter triages away.

### The first round

A reviewer's first prompt carries the whole diff, up to 128K characters. A
larger diff is cut down: the reviewer gets as many whole files as fit, followed
by a list naming every other changed file with its line counts, and reads those
itself. An `InFile` diff is never cut: the prompt only names its file.

A reviewer that first runs in a later round gets this same first prompt, with
the current diff.

### Later rounds

A reviewer keeps its conversation across rounds, so it still has every diff it
was sent before. Each later round it gets the findings still open, the
follow-ups (decided, so not to be reported again), those rejected as not a
problem (with the reason, so a reviewer that disagrees can report one again:
as a new finding, or under the id of an open entry for the same defect), and
one of:

- **nothing new**, when the diff is the same as the last one it got. It is told
  to check the code to see whether its findings still stand. An `InFile` diff
  always ends up here, since it never changes.
- **the whole new diff**, when it is at most 16K characters.
- **only the files that changed since its last round**, when the diff is
  larger. They are shown in full, in order, until the next one would not fit,
  followed by a list of the rest; together these take up to 12K characters.
  After them comes a list of the files that did not change since its last
  round (up to 4K characters).
- **just the list of all files in the change set**, when even the first
  changed file's diff does not fit, when no changed file has a diff to show
  (it is only named), or when the diff changed but no single file's diff did.
  The reviewer reads them itself.

The smaller limit keeps later rounds cheap, since everything sent stays in the
reviewer's conversation.

If no diff can be sampled, the reviewer is told so, and to check the code
rather than assume nothing changed.

## Reviewing without fixing

`reviewOnce(reviewers, task, diff, userRequest?, reviewerSelection?)` runs one
review pass and fixes nothing; there is no coder session. Reviewers get the
same first prompt as in a loop's first round, so `task`, `diff` and
`userRequest` mean what they do there. `reviewerSelection` defaults to
`ReviewerSelector.agentDriven`, and the picked reviewers run concurrently. A
`WholeRun` diff with no usable starting commit fails the flow. It returns a
[`ReviewReport`](../api/data-structures.md#review); `report.render` is markdown
to print or post on a PR. `flows/review.sc` uses it, with an `InFile` diff that
its first stage writes.

## Rosters

There are three ways to build the `reviewers` list:

- `allReviewers(agent)` gives you every reviewer in the catalog, each as a
  read-only agent built from `agent`. See
  [Custom reviewers](../using/reviewers.md).
- `minimalReviewers(agent)` gives you code-functionality, readability and test,
  plus every reviewer discovered in `.orca/reviewers/` or the global tier.
- `reviewerCatalog` holds the run's resolved definitions, as `.all` and
  `.minimal`, so that you can filter them yourself. Compose a `List[Reviewer]`
  from it, from `ReviewerPrompts` (the shipped entries alone), or from your own
  `Reviewer(ReviewerSlug(name), description, systemPrompt)`, and then pass it
  to `buildReviewers(agent, list)`.

## Selecting reviewers per round

`reviewerSelection` defaults to `ReviewerSelector.default`, which narrows the
roster in two ways. First, a picker running on `reviewAgent`'s
[cheap tier](choosing-agents.md#the-cheap-tier) chooses the reviewers for
round one, based on each reviewer's description and the changed paths. Second,
each later round re-runs only the reviewers that reported a finding in the
round before. In other words, a quiet reviewer stops costing a turn, but it
also does not see the later fixes. If the narrowing would leave no reviewer
while a lint finding keeps the loop going, the round-one selection runs again
and a step says so.

The available selectors are:

- `default`: the same as `narrowingAcrossRounds(agentDriven)`
- `allEveryRound`: the whole roster, every round, with no picker
- `agentDriven`: pick once with `reviewAgent.cheap`, and replay that pick every
  round
- `agentDriven(agent, instructions?)`: as above, with a picker and brief of
  your choice
- `narrowingAcrossRounds(base)`: adds the per-round narrowing on top of any
  `base` selector

Note that a reviewer's `files:` pattern gates whether the picker is offered it
at all, see [Custom reviewers](../using/reviewers.md#file-format).
