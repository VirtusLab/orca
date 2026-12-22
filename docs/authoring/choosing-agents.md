# Choosing agents

Every call that talks to an agent takes the agent as a parameter. You can name
it in one of two ways.

**The role agents: `planningAgent`, `codingAgent`, `reviewAgent`.** These are
harness agnostic. Each is resolved from [settings](../using/settings.md) and
defaults to claude. Use `planningAgent` for `Plan.*` calls, `codingAgent` for
the implementer's session, and `reviewAgent` for `allReviewers(...)`.
`planningAgent` is also the review loops' default scope arbiter, and files the
follow-up tickets at the PR step. The reviewer picker and the lint
summariser default to `reviewAgent`'s cheap tier. When you change the settings,
the whole flow follows. The shipped flows use only role agents.

`codingAgent` is also the run's primary agent: its cheap tier names the
branch, discovers the stack settings and writes the default commit messages.

**A specific harness and model: `claude.opus`, `codex.mini`,
`gemini.flash`.** Use a concrete accessor when a step needs a particular
harness or tier regardless of the settings, for example `claude.opus` for a
step that must have the strongest model. Note that `codingAgent.opus` does not
compile: model accessors exist only on concrete harnesses, so if you need a
specific model, name the harness. Any other model can be pinned with
`withModel(Model("…"))`. The models and accessors of each harness are listed in
[Backends](../api/backends.md).

## The cheap tier

`agent.cheap` is the harness's cheaper model:

- claude: haiku
- codex: mini
- gemini: flash
- grok: no cheaper model; `grok.cheap` is `grok`
- antigravity: low
- opencode: luna when the provider is openai, `claude-agent/haiku` when it is
  `claude-agent`, else haiku
- pi: no cheaper model; `pi.cheap` is `pi`

It is useful for one-shot summaries and pickers.

## Tool sets

`ToolSet` decides which tools exist at all for a given agent:

```scala
// ReadOnly: reads only, no shell, no edits. Reviewers, plan review, briefs.
val reviewer = claude.withReadOnly

// NetworkOnly: reads plus read-only network. Planners that must read an issue or PR.
val planner = claude.withNetworkOnly

// Full (the default): write-capable.
```

`NoTools` exists too; the runtime uses it for cheap one-shots.

What `NetworkOnly` grants differs per harness:

- claude: `WebFetch` and `WebSearch`, replaceable with `claude.withNetworkTools(...)`,
  plus Orca's own GitHub issue and PR read tool.
- codex: network access inside the `workspace-write` sandbox. Codex has no
  read-only-with-network sandbox.
- gemini: `web_fetch`.
- grok: web search, and `WebFetch` approved through `--allow`.
- antigravity: `search_web`, which no rule can deny, so `ReadOnly` grants it
  too. See [Backends](../api/backends.md#antigravity).
- opencode: `webfetch` and `websearch`.
- pi: `bash`. Pi has no web tool, and `bash` also writes.

## Auto-approval

`AutoApprove` decides which of the available tools run without a y/n prompt.
It matters only for interactive turns, and only with the `Full` tool set:

```scala
val limited =
  claude.withAutoApprove(AutoApprove.Only(Set("Read", "Edit", "Grep")))
```

`AutoApprove.Only` fits interactive flows, where a human answers anything
outside the set. Only claude enforces the set per tool; the table below shows
what each other harness does with `Only`.

```{warning}
In an autonomous turn nobody can answer the prompt, so a call outside the set
hangs. For an unattended run, the practical boundary is a sandbox, see
[Agent CLIs](../using/agent-clis.md).
```

## How strongly each harness enforces a limit

A `ToolSet` requests a restriction, and each harness enforces it differently.
When a harness cannot enforce the requested limit, the turn's output is marked
with `!`.

| `ToolSet`, `AutoApprove` | Claude Code | Codex | OpenCode | Pi | Gemini | Grok | Antigravity |
|---|---|---|---|---|---|---|---|
| ReadOnly, * | Hard | Hard | Hard | Hard | PromptOnly | Hard | PromptOnly |
| NetworkOnly, * | Hard | PromptOnly | Hard | PromptOnly | PromptOnly | Hard | PromptOnly |
| Full, All | Hard | Hard | Ignored | Ignored | Hard | Hard | Hard |
| Full, Only(_) | Hard | SandboxApprox | Ignored | Ignored | Ignored | Ignored | Ignored |
| NoTools, * | Hard | PromptOnly | Hard | Hard | PromptOnly | PromptOnly | PromptOnly |

The values mean:

- Hard: the CLI blocks the tools.
- PromptOnly: the agent is told about the restriction, but nothing blocks it.
- SandboxApprox: a sandbox approximates the set.
- Ignored: the harness cannot apply the restriction; auto-approval is always on
  there.

Note that a codex turn that continues a conversation with `Only` is Ignored
rather than SandboxApprox.

## Tuning an agent

Every harness shares these builders: `withModel`, `withCheapModel`,
`withAutoApprove`, `withSystemPrompt`, `withName` (which gives the agent its
own `agent` in the event log), `withReadOnly`, `withNetworkOnly` and
`withSelfManagedGit`. Each returns a new agent on the same harness. Agents on
the same harness can continue each other's conversations; see `chat.withAgent`
in [Talking to agents](talking-to-agents.md).

`withEffort(Effort.High)` sets the reasoning effort; `cheap` drops it when it
switches to a cheaper model. The levels are `Off`, `Minimal`, `Low`, `Medium`,
`High`, `XHigh` and `Max`, and each harness accepts some of them:

| Harness     | Levels                                       | Sent as                         |
|-------------|----------------------------------------------|---------------------------------|
| claude      | `Low` to `Max`                               | `--effort`                      |
| codex       | all                                          | `-c model_reasoning_effort=...` |
| pi          | all but `Max`                                | `--thinking`                    |
| opencode    | all; the model decides which apply           | the session model's `variant`   |
| gemini      | none; does not compile                       |                                 |
| grok        | all; the CLI refuses a level the model lacks | `--effort`                      |
| antigravity | `Low` to `XHigh`                             | `--effort`                      |

`withEffort` throws on a level the harness does not accept. In settings and
`orca config`, write the level after `@`, as in `claude:sonnet@high`; see
[Settings](../using/settings.md#agent-keys).

By default, the runtime owns git: every write-capable turn is told not to
commit, push or switch branches. `withSelfManagedGit` opts one agent out of
this rule.

To replace an agent for the whole flow, or to supply your own tool
implementations, see [Extending flows in code](extending.md).
