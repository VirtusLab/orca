# Pull requests

`import orca.pr.*` brings the PR helpers into scope. They build on the `gh`
tool described in [Git, GitHub and file tools](../api/tools.md).

## Opening a PR

There are two calls that open a PR, and one that only writes its description.

### `openPrIfGitHub`

`openPrIfGitHub(summarisingAgent, openFindings, title?, body?, context?, instructions?, readiness?): Option[PrHandle]`
pushes the branch, summarises the change and opens the PR, provided that
`gh.availability` says the checkout is on a reachable GitHub. Otherwise it
emits one step saying why and returns `None`; the run then finishes. This is
how every code-producing built-in flow ends.

The `None` cases are: no remote, a remote that is not GitHub, a GitHub host
that `gh` cannot reach, a run that changed no code, or a push or create that
the remote refused. The probe is skipped on a resume that replays the push
stage; a resume replays what its push and create stages recorded, a refusal
included.

### `openPrFromBranch`

`openPrFromBranch(summarisingAgent, openFindings, title?, body?, context?, instructions?, readiness?): PrHandle`
runs the same three stages, but fails the run when there is no GitHub remote
or `gh` login.

### `summarisePr`

`summarisePr(agent, diff, context?, instructions?): PrSummary` turns a branch
diff into a [`PrSummary(title, body)`](../api/data-structures.md#labels-and-handles),
ready for `gh.createPr`. `context` is an optional preamble that the model
anchors the description to. An oversized diff is truncated.

```{note}
Both open calls create stages, so they cannot be called inside a `stage(...)`
body. Call them at the top level of the flow.
```

### Draft PRs

Both open calls, like `gh.createPr`, open a draft when the run gets `--draft`,
and a ready PR otherwise. A flow can override this with
`readiness = Some(PrReadiness.Draft)` or `Some(PrReadiness.Ready)`. It applies only to a PR the run opens: a PR
already open for the branch is reused with its state unchanged.

### Findings, title, body and context

`openFindings` is the final review's
[`OpenFindings`](review.md#what-comes-back). The PR body lists each entry under
"Open review findings": its title, its location if it has one, and the reason
it is open. If the review was skipped, a line says so. Findings the fixer judged
out of scope go under "Follow-ups" instead, in the same shape. Findings it
rejected as not a problem are not in the PR, except a lint or check finding no
later gate run cleared, which stays open. Both sections also go to the run
output, including when the PR fails.

`title` and `body` are functions `PrSummary => String` that rewrite the
generated text. `context` defaults to the run's prompt, and with that default
the summariser adds `Closes #N` for each issue the prompt names. If you pass
your own `context`, you need to add the `Closes` line yourself, through
`body`:

```scala
val issue = gh.readIssue(handle)   // handle: an IssueHandle

openPrIfGitHub(
  summarisingAgent = codingAgent,
  openFindings = openFindings,
  context = Some(issue.body),
  body = s => s"${s.body}\n\nCloses #42."
)
```

After a PR is opened, the run returns your checkout to the branch you started
on, see [Branches, resume and worktrees](../using/run-lifecycle.md).

## Writing your own PR body

A flow that opens or updates its PR with bare `gh` calls can still report the
open findings in the same way, using three helpers:

- `bodyWithOpenFindings(body, open)` returns `body` with the "Open review
  findings" and "Follow-ups" sections appended, or unchanged when nothing is
  open and the review ran.
- `reportOpenFindings(open)` prints those sections to the run output. Call it
  before your PR step.
- `recordOpenedPr(pr)` records the PR URL as the run's published work, so that
  the checkout returns to the starting branch and the closing summary names
  the PR. Call it inside the stage that opened the PR, so that the stage's
  commit carries the record for resume.

The `gh` writes are idempotent, so a stage that opens a PR or posts a comment
is safe to re-run after a crash. See the
[authoring rules](stages.md#authoring-rules) and [`gh`](../api/tools.md#gh).
