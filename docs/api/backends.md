# Backends

A **backend** is a harness as a flow sees it. The backends are
available in a flow body as the agents `claude`, `codex`, `opencode`, `pi`,
`gemini`, `grok` and `antigravity`. They all expose the same calls, described in
[Talking to agents](../authoring/talking-to-agents.md):

- durable: `session(name, seed): FlowSession`, then `.run(prompt)` or
  `.resultAs[O].run(input)` on the session
- one-shot: `run(prompt)`, or `resultAs[O].{autonomous,interactive}.run(input)`
- ephemeral multi-turn: `chat(): Chat`, then `.run(prompt)` or
  `.resultAs[O].{autonomous,interactive}.run(input)` on the chat

Note that `interactive` exists only on `resultAs[O]`. [`FlowSession` and
`Chat`](data-structures.md#conversations) are the handles you get back.

All backends also share the builders `withModel`, `withCheapModel`,
`withAutoApprove`, `withSystemPrompt`, `withName`, `withReadOnly`,
`withNetworkOnly` and `withSelfManagedGit`; see
[Choosing agents](../authoring/choosing-agents.md) for what each one does. All
but `gemini` also have `withEffort`.
`Model` wraps a model id string.

The sections below describe what differs between the backends: which model
accessors each one has, and how it is driven. A "bare" backend is the accessor
with no model chosen, for example plain `claude`; `cheap` is the model that
`agent.cheap` picks for that backend.

## `claude`

Claude Code. Bare `claude` is Opus with the 1M-token context window. The model
accessors are `haiku`, `sonnet`, `opus` and `fable`; `cheap` picks haiku, and
`withModel(Model)` sets any model id.

Use `claude.sonnet` or `claude.haiku` for cheap one-shot calls, and
`claude.fable` for the hardest ones.

`withNetworkTools(...)` replaces the tools the `NetworkOnly`
[tool set](../authoring/choosing-agents.md#tool-sets) grants.

## `codex`

OpenAI Codex. Bare `codex` pins GPT-6.2 Sol, which needs a codex CLI version that
has this model. The model accessor is `mini`, which is GPT-6 Luna; `cheap`
picks mini, and `withModel(Model)` sets any model id.

## `opencode`

[OpenCode](https://opencode.ai) 2.x, driven over HTTP and SSE against a
headless `opencode serve`. Earlier versions are not supported. The server is
started lazily and shared for the
[attempt](../glossary/users.md#flows-and-runs); sessions survive the server.
OpenCode inherits your configured providers and auth.

OpenCode spans providers, so models are provider-qualified. The model accessors
are `anthropicOpus`, `anthropicSonnet`, `anthropicHaiku`, `openaiAstra`,
`openaiSol` and `openaiLuna`. `cheap` is provider-matched: openai maps to luna,
anything else to anthropicHaiku. To choose another model, use
`withModel(providerModel)` or `withModel(provider, modelId)`, for example:

- `opencode.withModel("openai/gpt-6-luna")`
- `opencode.withModel("ollama", "llama3.1")`

## `pi`

[Pi](https://pi.dev/), driven through `pi --mode rpc`. Provider and model
selection follow Pi's own configuration; to pick one, use
`withModel(Model("provider/model"))`. Interactive calls can ask clarifying
questions through Orca's `ask_user` bridge.

`withEffort` replaces a thinking level given in the model (Pi's `sonnet:high`
form). Pi lowers a level the model does not support to the nearest one it does.

## `gemini`

Google Gemini CLI, driven via `gemini --output-format stream-json`. Bare
`gemini` pins Gemini 4 Carbon. The model accessor is `flash`, which is
Gemini 4 Hydrogen; `cheap` picks flash, and `withModel(Model)` sets any model
id.

Structured output is prompt-enforced, since Gemini has no schema flag.
`withReadOnly` maps to `--approval-mode plan`.

## `grok`

Grok Build, driven through `grok -p --output-format stream-json`. Bare `grok`
runs grok's configured default model; `withModel(Model(...))` passes another
id verbatim, and `cheap` is the agent itself. `withEffort` levels a model
doesn't offer are refused by the CLI. See
[Grok Build](../using/agent-clis.md#grok-build) for its limitations.

## `antigravity`

Google's Antigravity CLI, run as `agy`, driven via `agy --output-format
stream-json`. Bare `antigravity` pins Gemini 4 Hydrogen. The model accessor is
`low`, which is `gemini-4-hydrogen-low`; `cheap` picks low, and
`withModel(Model)` sets any model id. `withEffort` accepts `Low` to `XHigh`,
and is ignored for a model id that names its own effort
(`gemini-4-hydrogen-high`).

Structured output uses agy's `--json-schema`. Interactive calls with the full
tool set can ask clarifying questions through Orca's `ask_user` bridge, which
Orca registers in `.agents/mcp_config.json` for the turn. With a restricted
tool set they cannot, since the rule that denies MCP tools also denies
`ask_user`. The restricted tool sets deny writes, shell and MCP calls by rule,
but agy cannot remove tools and some were never checked against the rules, so
Orca treats every restricted tool set as enforced only by the prompt.
`search_web` cannot be denied, so `withReadOnly` still allows web search. A tool call agy denies in headless
mode ends the turn as a failure.

## Tool set enforcement and settings

How strongly each backend enforces a `ToolSet` is tabulated in
[Choosing agents](../authoring/choosing-agents.md#how-strongly-each-harness-enforces-a-limit).

In `settings.properties` a backend is named by the same word; see
[Settings](../using/settings.md#agent-keys) for the value form.
