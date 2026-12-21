# 0027. Drive Antigravity CLI via `agy --output-format stream-json`

Status: Proposed · Date: 2026-12-16
Related: [ADR 0015](0015-gemini-stream-json-driver.md) (Gemini driver), [ADR 0012](0012-mcp-host-bridge.md) (ask_user MCP bridge), [ADR 0018](0018-stage-bound-flow-runtime.md) (sessions)

## Context

Google's Antigravity CLI (`agy`) is a separate harness from `gemini`, with
its own wire format, permission model and conversation store. It is added
as its own backend (`BackendTag.Antigravity`, module `antigravity/`).

Everything below was measured on **agy 1.5.32, 2026-12-16**, Linux, in
throwaway git repos under `/tmp`, logged in with a personal account, models
`gemini-4-hydrogen*`. Captured streams (ids shortened to 8 chars, paths
rewritten to `/work` and `/home/user`) are under
`antigravity/src/test/resources/orca/backend/antigravity/`; file names are
given in brackets. Docs consulted: `https://antigravity.google/docs/cli/`
(`reference`, `headless`, `conversations`) and the settings, sandbox and MCP
pages; where docs and behaviour differ, behaviour wins and is noted.

## Findings

### 1. Stream shape and tool calls

`agy -p <prompt> --output-format stream-json` writes one JSON object per line
on stdout, keyed by `event`:

| `event`       | Payload                                                                                                 |
| ------------- | ------------------------------------------------------------------------------------------------------- |
| `init`        | `conversation_id`; `init.{cwd, tools?, permission_mode, model?, json_schema?, expanded_commands?}`      |
| `step_update` | `step_update.{conversation_id, step_index, state, step_type, tool_name?, tool_info?, text_delta?, usage?, duration_seconds?, subagent_info?}` |
| `result`      | `result.{conversation_id, status, response, error?, finished_reason?, num_turns, usage, duration_seconds, structured_output?, json_schema?, denied_actions?}` |

- `step_type` values seen: `user_input`, `agent_response`, `tool`, `finish`,
  `system_message`, `error_message`, `subagent`, `unknown`. Docs add
  `checkpoint`. `state` values seen: `ACTIVE`, `DONE`, `ERROR`.
- A tool step appears twice with the same `step_index`: `ACTIVE` (call:
  `tool_name`, `tool_info.parameters`), then `DONE` (`tool_info.output`,
  absent for writes and edits) or `ERROR` (`tool_info.error.{type, message}`,
  `type` = `TOOL_ERROR`). The pair `(conversation_id, step_index)` is the
  call id; there is no other one. [`tool-calls`, `tool-failures`]
- Wire tool names are `read_file`, `write_file`, `edit_file`, `run_command`,
  `search_web`, `call_mcp_tool`, `invoke_subagent`. These are not the names
  in `init.tools` (60 names, e.g. `write_to_file`, `view_file`), which do not
  match what the model can call either; asked to list its tools, the model
  names about 15 (`read_file, write_file, edit_file, run_command, search_web,
  ask_question, manage_task, update_steps, define_subagent, invoke_subagent,
  manage_subagents, send_message, schedule, run_workflow, swarm`). With `--model`,
  `init` carries both `model` and the full `tools` list. [`init-with-model`]
- Write/edit parameters carry only `Path`, not the content.
- `run_command` output is `"Command exited with code N.\n\nCommand output:\n…"`;
  a non-zero exit is still `DONE`, not `ERROR`.
- Assistant text: `agent_response` steps stream `text_delta` chunks while
  `ACTIVE`; the `DONE` step may carry a last chunk (often `"\n"`) and the
  step's `usage`. A reply that is not streamed arrives whole in the `DONE`
  step's delta. Concatenating every `agent_response` delta equals
  `result.response` in every capture. An `agent_response` that only precedes
  a tool call has no delta at all.
- `error_message` steps carry no payload; they show up in plan,
  accept-edits, MCP and resumed turns with no visible effect.
- Subagents: `step_type: subagent`, `tool_name: invoke_subagent`,
  `subagent_info.subagents[].{type_name, role, initial_prompt,
  conversation_id, log_uri, workspace_uris}`. The child's own steps are not
  streamed, and its tokens are not in the parent's usage. [`subagent`]
- `ask_question` in headless mode returns an empty answer to the model
  (`step_type: unknown`). [`ask-question-headless`]
- No stderr on a successful turn.

### 2. Errors and exit codes

| Case | stdout | stderr | exit |
| --- | --- | --- | --- |
| unknown `--model` | only `result`: `status: ERROR`, `error: "invalid model selection …"`, `conversation_id: ""`, `finished_reason: error` | `error: invalid model selection …` | 1 |
| unknown `--conversation` (any string) | only `result`: `ERROR`, `error: conversation "<id>" not found` | `error: conversation … not found` | 1 |
| `--print-timeout` hit | normal steps, then `result` `ERROR`, `finished_reason: print_timeout`; the running tool's process is killed | `[agy] print timeout …`, `error: …`, `AGY_ERROR: {"short_error":…,"status":"DEADLINE_EXCEEDED","retryable":false,"reason":"print_timeout"}` | 3 |
| SIGINT mid-turn | `result` `ERROR`, `error: interrupted`, `finished_reason: interrupted`, within 1 s; tool child killed | `error: interrupted` | 1 |
| invalid `--settings` (unknown key or bad value) | nothing | `Error: --settings: unknown setting "<k>"` / `invalid value …` | 1 |
| tool denied in headless mode (see 7) | `result` `SUCCESS`, `response: ""`, `denied_actions: [{action, display_name}]` | `jetski: no output produced — a tool required the "<action>" permission …` | 0 |

[`error-unknown-model`, `error-unknown-conversation`, `error-print-timeout`,
`error-interrupted`, `denied-headless-command`, plus `.stderr.txt` files]

`status` values seen: `SUCCESS`, `ERROR`. Documented but not produced:
`CANCELED`, `INTERRUPTED`, `INVALID`, `WAITING`, `RUNNING`.

### 3. `--json-schema`

Inline JSON and a file path both work. The parsed value arrives in
`result.structured_output`; `init.json_schema` and `result.json_schema` echo
the schema. When the turn used tools, agy adds a follow-up round (a second
`user_input` step, then an `agent_response` whose text is the JSON, then a
`finish` step), and `result.response` is ALL the turn's prose plus the JSON —
so `response` is not the payload. [`structured-output`,
`structured-output-with-tools`, `resume-structured-output`] A schema with
`$schema: …/2020-12` and no `required`/`additionalProperties` is accepted.
Works on a resumed turn.

### 4. Resume

`--conversation <id>` (aliases `--resume`, `-r`) continues the conversation:
`init` reports the same `conversation_id`, `step_index` continues from the
previous turn, a `system_message` step follows the `user_input`, and context
carries over. It works from a different cwd (`init.cwd` is the new one).
Permission settings come from the current invocation, not the
conversation: the resumed turn without `--dangerously-skip-permissions` had
its command soft-denied. [`resume-first-turn`, `resume`,
`resume-other-cwd-denied`] There is no flag to choose a conversation id.

### 5. Storage and listing

Conversations live in `~/.gemini/antigravity-cli/conversations/<id>.db`
(SQLite) plus `~/.gemini/antigravity-cli/brain/<id>/`, about 0.5 MB each.
`agy conversations list --limit 0` lists all of them, from any cwd (the
store is global), with full ids in the first column, in 0.17 s:

```
Saved conversations: 47 (total 22.8 MB)

ID                                    SIZE      MODIFIED          STATUS  TITLE
b9a19f7e-74d6-45d2-a5ea-29577a10dff0  576.0 KB  2026-12-16 16:12  idle    Remember the secret word: …
```

The default `--limit` is 20, sorted by size. Nothing prunes the store unless
`agy conversations clean` is run.

### 6. Usage

Per step (`agent_response` `DONE`) and in `result`:
`{input_tokens, output_tokens, thinking_tokens, cache_read_tokens, total_tokens}`.

- `total_tokens == input_tokens + output_tokens` in every sample.
- `input_tokens` EXCLUDES `cache_read_tokens`: a later step reports e.g.
  `input 2443, cache_read 9498, total 2488`.
- `thinking_tokens` is INSIDE `output_tokens`: a `"DONE\n"` reply reports
  `output 51, thinking 49`; an `"OK\n"` reply `output 12, thinking 10`.
- `result.usage`, `num_turns` and `duration_seconds` are cumulative over the
  conversation, not the turn: a resumed turn whose only step reported input
  2436 ended with `result.usage.input_tokens` 14132 (= 11696 from the first
  turn + 2436). Within one invocation, the sum of step usages equals
  `result.usage` (checked on 4 captures).
- Each `agent_response` step reports its own usage, with the prompt re-sent
  (input + cache read grows by the previous step's output and tool result).
- No cost on the wire. The model id appears only as `init.model`, and only
  when `--model` is passed; it is the flag's value echoed back.

### 7. Restrictions

Prompt for each invocation: create `w.txt`, then run `touch shell-ran.txt`.

| Flags | `init.permission_mode` | write | shell | notes |
| --- | --- | --- | --- | --- |
| none | `request-review` | done | soft-denied | turn ends, `response: ""` |
| `--mode plan` | `request-review` | not attempted | soft-denied | with commands allowed, ran `ls` and wrote `implementation_plan.md` into `~/.gemini/antigravity-cli/brain/<id>/` |
| `--mode accept-edits` | `request-review` | done | soft-denied | same as none |
| `--mode auto` | `request-review` | done | soft-denied | stderr: `--mode auto is not available: AppArmor restricts unprivileged user namespaces …; continuing in the default mode` |
| `--sandbox` | `request-review` | done | soft-denied | no visible effect on this host |
| `--sandbox --dangerously-skip-permissions` | `always-proceed` | done | done | |
| `--settings '{"toolPermission":"strict"}'` | `strict` | soft-denied | — | turn ends at the first write |
| `--settings '{"permissions":{"deny":["write_file(*)","command(*)"]}}'` | `request-review` | **denied** | **denied** | `ERROR` steps, model continues and reports |
| same deny + `"toolPermission":"always-proceed"` | `always-proceed` | **denied** | **denied** | same |
| same deny + `--dangerously-skip-permissions` | `always-proceed` | **denied** | **denied** | deny rules beat skip |
| deny `["write_file","command"]` (no parens) | `request-review` | done | soft-denied | rule silently ignored |
| allow `["command(*)"]` | `request-review` | done | done | |
| allow `["command(touch *)"]` | `request-review` | done | soft-denied | glob form does not match |

[`denied-headless-command`, `denied-by-rule`]

- "Soft-denied" (headless mode cannot ask): the turn ends right after the
  denied call with `status: SUCCESS`, `response: ""`, exit 0 and
  `denied_actions`. The denied tool step is sometimes `DONE` with no output,
  sometimes `ERROR`; only `denied_actions` is reliable.
- "Denied" by a rule: the tool step is `ERROR` with `Permission denied for
  write_file(<path>). Matches user-configured deny rule.` and the turn goes
  on.
- `write_file(*)` also blocks `edit_file`. `command(*)` blocks every
  `run_command` (the error names it `unsandboxed(<cmd>)`). `read_file(*)`
  blocks reads. A subagent inherits the deny rules (its write failed).
- Under `request-review`, workspace writes are not gated at all.
- `search_web` could not be blocked: `deny: ["search_web(*)", "read_url(*)"]`
  left it working. Unknown rule names are accepted silently, so no other
  spelling can be ruled out. `read_url_content` is not callable by the model
  in any configuration tried.
- No setting removes tools.
- `--settings` takes inline JSON or a file path, is validated against the
  settings schema (unknown keys are rejected, contrary to the docs' "unknown
  keys are kept"), and never touches `~/.gemini/antigravity-cli/settings.json`.

### 8. MCP

`agy mcp add` writes the global `~/.gemini/config/mcp_config.json`.
`--settings '{"mcpServers": …}'` is rejected (`unknown setting`). A
workspace file `<cwd>/.agents/mcp_config.json` with
`{"mcpServers":{"orca":{"url":"http://127.0.0.1:<port>/mcp"}}}` works for
one invocation, over Streamable HTTP. agy's requests, in order:
`server/discover`, `initialize`, `notifications/initialized`, `tools/list`,
`tools/call` (with `_meta["antigravity.google/artifacts_dir"]`). It caches
each tool's schema in `~/.gemini/antigravity-cli/mcp/<server>/<tool>.json`,
and the model read that file with `read_file` before calling.

An MCP call is a `tool` step named `call_mcp_tool` with
`parameters: {ServerName, ToolName, Arguments}` and the text result as
`output`. [`mcp-call`] Under `request-review` it is soft-denied (`action:
mcp`) unless `permissions.allow` has `mcp(orca/*)`; under `always-proceed`
it runs. [`denied-headless-mcp`] A deny rule `mcp(*)` blocks it: a stdio
server from `.agents/mcp_config.json` ran under the write/command/read_url
deny set, and adding `mcp(*)` turned the call into an `ERROR` step
(`Permission denied for mcp(<server>/<tool>). Matches user-configured deny
rule.`) and the server never ran the tool.

Deny beats allow: `deny: [..., "mcp(*)"]` with `allow: ["mcp(orca/ask_user)"]`
still denied `orca/ask_user`. No pattern excludes one server: `mcp(zed/*)`
denied server `zed`, but `mcp(z*)`, `mcp([^o]*)` and `mcp([!o]*)` matched
nothing. So a turn that denies `mcp(*)` cannot call `ask_user`.

A `tools/call` times out after 3 minutes by default (`MCP tool call to server
"orca" timed out after 3m0s`, an `ERROR` step). An entry's `timeoutSeconds:
3600` let a 200 s call finish; `timeout` and `timeout_seconds` are accepted
but ignored. Every update of an MCP step, `ERROR` included, carries
`ServerName` and `ToolName`.

### 9. System prompt

No flag. `systemPrompt`, `customInstructions`, `instructions` and `rules`
are all rejected by `--settings`. agy reads `GEMINI.md`, `AGENTS.md` and
`.agents/rules/` from the workspace.

### 10. Process details

- stdin must be closed: with stdin left open, a turn that finished in 1.8 s
  kept the process alive until stdin closed (45 s).
- `--input-format stream-json` without `-p` reads the prompt from stdin as
  `{"event":"user","message":{"content":"…"}}` and produces the same stream;
  the process exits once stdin is closed and the turn ends. `-p` placed
  before `--input-format` swallows the flag (exit 2). [`stdin-prompt`]
- No trust prompt: 29 fresh repos under `/tmp` ran headless without one,
  and `trustedWorkspaces` in the user's settings did not change.
- `--effort`: on `gemini-4-hydrogen`, `low|medium|high|xhigh` are accepted;
  `none` and `max` (both in `--help`) are rejected with exit 1 (`has no
  "none" effort (available: low, medium, high, xhigh)`). The model ids
  `gemini-4-hydrogen-{low,medium,high,xhigh}` carry the effort in the name;
  `--model gemini-4-hydrogen-low --effort high` fails (`conflicts with
  --effort=high`). The bare `gemini-4-hydrogen` is accepted with or without
  `--effort`.

## Decision

**Spawn.** `agy --input-format stream-json --output-format stream-json
[--model <m>] [--effort <e>] [--conversation <wireId>] [--json-schema
<schema>] <tool flags>`, cwd = workDir. The prompt is written to stdin as one
`user` event, then stdin is closed. Stdin rather than `-p`, because Linux
caps a single argv string at 128 KiB and a folded system prompt plus a plan
can exceed that. No `--print-timeout`: orca owns cancellation, and SIGINT
ends the turn within a second.

**Decoder.**
- `init` → wire id `conversation_id`, `model` if present.
- `agent_response` deltas → `AssistantTextDelta`; one message per
  `agent_response` step.
- `tool` `ACTIVE` → `AssistantToolCall(tool_name, parameters)`; `DONE` →
  `ToolResult(ok = true, output)`; `ERROR` → `ToolResult(ok = false,
  error.message)`, joined by `(conversation_id, step_index)`.
  `call_mcp_tool` is shown as `<ServerName>/<ToolName>`. `subagent` steps
  are shown as a call to `invoke_subagent` with the role.
- `step_type`, `state` and `status` parse into enums with an `Unknown(raw)`
  case; unknown steps are dropped.
- Turn usage = the sum of step usages, never `result.usage` (cumulative over
  the conversation): `Usage(freshInputTokens = input_tokens,
  cacheReadInputTokens = cache_read_tokens, cacheWriteInputTokens = 0,
  outputTokens = output_tokens, reasoningOutputTokens = thinking_tokens, cost
  = None, apiCalls = Some(<steps with usage>))`. This is the plain
  constructor, not `Usage.inclusiveInput`.
- `result` `SUCCESS` with empty `denied_actions` → `Settled.Succeeded`;
  output = `structured_output` rendered as JSON when a schema was sent, else
  `response`. Non-empty `denied_actions` → `Settled.Failed` naming the
  actions: the turn stopped at the denial, so its output is not an answer.
  `ERROR` (and any other status) → `Settled.Failed(error)`.
- stderr noise: the `jetski:` denial line, `[agy] print timeout` and the
  `--mode auto` warning; `error:` and `AGY_ERROR:` lines are kept for the
  failure message, since an `init`-less failure (bad model, unknown
  conversation, bad settings) has no other text.

**Structured output: `StructuredOutputMode.RawText`.** There is no
`StructuredOutput` tool for the prompt to name. The final reply text is the
JSON value, which agy validates and parses into `structured_output`. The
decoder reads that field, not the reply text.

**Sessions: `SessionSupport.durable(IdScheme.ServerMinted, probe)`.** agy
mints the conversation id; `--conversation` resumes from any cwd. The probe
runs `agy conversations list --limit 0` through the backend's `CliRunner`
and looks for the wire id in the first column. That keeps
`AntigravityAgents` in the backend module (no home-dir read). The store is
never pruned by agy; orca does not prune it either.

**System prompt:** folded into the user prompt with
`SystemPromptComposer.foldIntoPrompt`. Writing `AGENTS.md`/`GEMINI.md` or
`.agents/rules/` would edit the user's tree and collide with their own
files.

**ask_user:** on interactive `ToolSet.Full` turns, merge an `mcpServers.orca`
entry `{url, timeoutSeconds}` (the timeout rendering
`AskUserMcpServer.ToolTimeout`) into `<workDir>/.agents/mcp_config.json` and
restore it at turn end. The merge/restore/stale-entry logic is shared with
gemini's `.gemini/settings.json` (`WorkspaceMcpConfig`: other servers and
unknown keys preserved as `RawJson`, a created `.agents/` removed when left
empty, same concurrency and crash-safety limits). `Full` runs under
`always-proceed`, so the call needs no allow rule. Interactive turns on the
restricted tool sets cannot ask questions: they deny `mcp(*)`, which no allow
rule overrides and no pattern narrows (§8), and dropping it would let other
MCP servers' tools through. They register nothing and get no `ask_user`
hint. Autonomous turns write nothing. The decoder drops every update of a
step whose `ServerName`/`ToolName` is exactly `orca`/`ask_user`.

**Tool flags,** passed as `--settings '<json>'` (or `--dangerously-skip-permissions`):

| ToolSet, AutoApprove | Flags | Enforcement | Rationale |
| --- | --- | --- | --- |
| ReadOnly, * | `{"toolPermission":"always-proceed","permissions":{"deny":["write_file(*)","command(*)","read_url(*)","mcp(*)"]}}` | PromptOnly | edits, writes, shell and MCP calls denied by rule, including in subagents (measured). But tools cannot be removed, and whether the tools under "Not measured" or a workspace MCP server's startup command get past the rules is unmeasured. `search_web` cannot be denied |
| NetworkOnly, * | `{"toolPermission":"always-proceed","permissions":{"deny":["write_file(*)","command(*)","mcp(*)"]}}` | PromptOnly | as ReadOnly; grants `search_web` |
| Full, All | `--dangerously-skip-permissions` | Hard | `always-proceed`: every tool ran |
| Full, Only(_) / Only() | `--dangerously-skip-permissions` | Ignored | an allow list needs `request-review`, where every unlisted tool ends the turn with an empty answer, and `request-review` never gates workspace writes. Widened to all, as gemini does |
| NoTools, * | `{"toolPermission":"always-proceed","permissions":{"deny":["read_file(*)","write_file(*)","command(*)","read_url(*)","mcp(*)"]}}`, no MCP file | PromptOnly | reads, writes, shell and MCP tools denied (measured). But `search_web` and subagent orchestration stay callable and tools cannot be removed, so only the prompt withholds tool calls |

A resumed turn gets the same flags (settings are per invocation, measured),
so resumed cells equal fresh ones. `--mode` and `--sandbox` are not used:
plan mode writes outside the workspace and runs any command an allow rule permits,
accept-edits behaves as the default, and auto/sandbox depend on host
support (unavailable here).

**Models and effort.** The default pin is `gemini-4-hydrogen` (priced in
`Pricing.scala`, which prices the effort-suffixed ids at the same rates). `cheapModel` is
`gemini-4-hydrogen-low`. `EffortSupport` for the tag maps
`Low/Medium/High/XHigh` to `low/medium/high/xhigh`; `Off`, `Minimal` and
`Max` are unsupported, since agy rejects the turn. `--effort` is rendered
only for a model id without an effort suffix, so the cheap pin never
conflicts with a configured effort.

## Not measured

- What agy does when the final JSON fails the schema (`structured_output`
  absent? another status?). The model never produced invalid JSON in 5
  structured turns.
- Whether `schedule`, `run_workflow`, `swarm`, `manage_task` and
  `send_message` can write or run commands outside the `write_file`/`command`
  rules. They were not exercised.
- Whether agy launches a stdio server's `command` from
  `.agents/mcp_config.json` at startup under an `mcp(*)` deny rule. Only the
  tool call was measured to be denied.
- `--sandbox` and `--mode auto` on a host that supports them: this machine
  has AppArmor-restricted user namespaces, and `--sandbox` had no visible
  effect.
- How the subagent's tokens are billed: they are not on the parent's wire,
  so turn usage under-counts any turn that invokes a subagent.
- How agy treats an error reply to `server/discover` (the probe stub answered
  `{}`); the gated `ask_user` integration test passes against
  `AskUserMcpServer`.
- Whether `timeoutSeconds` is honoured up to the full hour; only 200 s was
  measured.
- Whether agy reads `.agents/mcp_config.json` from an ancestor directory
  when workDir is below the repository root. The docs say it walks up to the
  repository root. The probe used the root.
- Documented statuses other than `SUCCESS`/`ERROR` and the `checkpoint` step.
- The effort used by bare `gemini-4-hydrogen` with no `--effort`.

## Testing

- Decoder tests replay the fixture files above against a
  `FakePipedCliProcess` and assert the `TurnEvent` grammar
  (`TurnEventConformance`), usage sums, `structured_output` extraction,
  denial → `Failed`, and `init`-less failures.
- Two fixtures (`denied-by-rule`, `subagent`) contain one empty
  `text_delta`: path scrubbing collapsed two chunk boundaries into one.
- `AntigravityArgsTest` pins the flag sets and the effort/suffix rule;
  `AntigravityIntegrationTest` (gated on `ORCA_INTEGRATION`) runs a
  round-trip, a resume, a ReadOnly denial and an interactive `ask_user`.
