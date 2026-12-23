# Working on Orca

Internals, architecture, and coding conventions for hacking on the library
itself. Build/test commands and the recipes for running a locally modified
orca live in [CONTRIBUTING.md](CONTRIBUTING.md); end-user documentation at
[orca.virtuslab.com](https://orca.virtuslab.com) (source in `docs/`).

Orca is implemented in Scala 3 on top of [Ox](https://ox.softwaremill.com/)
for structured concurrency, [tapir](https://tapir.softwaremill.com/)'s
schema model to describe and render JSON Schema (derived by
`orca.json.SchemaDerivation`, in `trusted`), and
[jsoniter-scala](https://github.com/plokhotnyuk/jsoniter-scala) for codec
generation.

## Project layout

The module tree and dependency graph are in
[docs/development.md](docs/development.md#layout).

The runner module owns the `flow` entry point (`package orca`) and wires
defaults via `DefaultFlowContext` and `DefaultFlowControl` (`package orca.runner`); the stage
setup/teardown/recovery state machine is `orca.lifecycle.FlowLifecycle`, in the
`lifecycle` module; what runner and shell use from it is `private[orca]`.
The terminal UI lives in `orca.runner.terminal`, behind an `Interaction`, so
swapping it for a Slack or HTTP equivalent is one substitution at the call
site rather than rewiring modules.

The user-facing surface lives in `package orca` (the `flow` entry, the tool
accessors — including `planningAgent`/`codingAgent`/`reviewAgent`, the
backend-agnostic role accessors (ADR 0020) — `stage`/`display`/`fail`,
`JsonData`, `OrcaArgs` and the `RunTarget` its flags parse into).
Implementations live in
focused subpackages: `orca.tools` (os-backed git/gh/fs impls + their traits),
`orca.gitref` (validated branch names and commit hashes, and `Head`),
`orca.json` (`JsonData` and `JsonCodec` in `trusted`; `RawJson`, whole-file
`JsonFile` documents),
`orca.agents` + `orca.backend` (LLM SPI, `SessionSupport`, per-backend
decoders; the SPI is `private[orca]` or `private[backend]`, so a new harness
is added in orca itself), `orca.subprocess` (subprocess shim), `orca.events`
(event bus), one `orca.backend.<backend>` per coding agent, `orca.lifecycle`
(run setup, recovery and teardown), and `orca.runner` / `orca.runner.terminal`
(wiring + terminal UI). The flow module adds
`orca.{plan,review,pr,progress}`.

### Safe mode

Modules are moving, bottom-up, onto Scala's safe mode, where code may only
reference safe-mode or `@assumeSafe` definitions. The main sources of `tools`,
`flow`, `lifecycle` and every backend module compile with
`-language:experimental.safe` (their tests do not); `runner` and `shell` are
plain (wiring, terminal, logging, file locks). `trusted` is the only module
where `@assumeSafe` appears (`AssumeSafeScopeTest`):

- Capabilities (`orca.effect`): `FileSystem`, `Processes`, `Network`,
  `Clock`, `Random`, `Terminal`. Each is a `caps.SharedCapability` whose
  members perform the effect; its `live` mint is `private[orca]` and not
  `@assumeSafe`, so only tests and the entry points (`flow(...)` and the
  shell's `Main`) create one; everything below them takes it as `using`.
  `Host` bundles all six; each capability's companion derives it from a `Host`
  in scope. A flow body gets a `Host` from `flow(...)`.
- Facades over libraries safe code can't reference: `orca.prelude`,
  `orca.logging.Logger`, `orca.concurrency` (with `Ref`), `orca.mcp`,
  `orca.json.{JsonData, JsonCodec, JsonSchemas}`.
  Safe code uses `derives JsonCodec` where plain code uses `derives
  ConfiguredJsonValueCodec`.
- Effect implementations (`QuietProc`, `OsPipedSubProcess`, `JdkHttpClient`,
  `CookieScan`) are not `@assumeSafe`; safe code reaches them
  through a capability only (`SafeModeExposureTest`).

The capability rules, in safe modules ([ADR
0026](adr/0026-safe-mode-and-effect-capabilities.md) has the reasons, what is
untracked by design, and what safe mode does and does not guarantee):

1. A method that performs an effect on the caller's thread takes the
   capability as `(using ...)`.
2. A capability arrives only as a `using` parameter; no field or other
   parameter holds one (`NoStoredCapabilityTest`).
3. Work that runs later on forks, actors or finalizers is charged at the call
   that starts it.
4. Leaf code names its exact capabilities; code that runs an agent or starts a
   stage, and flow-script surface, takes `Host`.
5. A trait names exact capabilities when the effect is its contract, and takes
   `Host` when implementations differ in mechanism.

Safe mode does not turn on separation checking; files that need it import
`separationChecking`.

`lifecycle` takes the PATH probe and the worktree file lock (`WorktreeLock`) as
values from `flowEntry`. A backend's `*Agents` object, and its `*AgentsTest`,
lives in the backend's module; `ClaudeAgents`, `CodexAgents` and
`GrokAgents` live in `runner` (same package), because their session probes look
under `os.home`, which safe code can't read. A `*Agents.default` takes the capabilities it needs
as `using`; the `flow(...)` factory slot's `Host` supplies them. `*Agents` builds the disk-reading session
probe (`CodexBackend.rolloutProbe`) and the factory for the `GitTool` the
backend reads through, and passes them to the backend: a backend starts
processes only through its `CliRunner`. A probe or factory that needs a
directory takes it as an argument, and the backend passes its own `workDir`.

`JsonData` derives schemas with `SchemaDerivation`, because tapir's Magnolia
`Schema.derived` fails capture checking. It ignores tapir's schema annotations, and the
`*SchemaParityTest` suites pin its output to tapir's; `SchemaParityCoverageTest`
fails when a derivation site has no parity entry.

Migrating a module: sbt reports only 100 errors; `set ThisBuild / maxErrors
:= 2000` shows them all.

#### Compiler workarounds

Revisit on each Scala or library upgrade: undo a workaround, and keep the undo
if the forced rebuild stays clean.

| Issue (Scala 3.10.1) | Upstream | Workaround | Where |
|---|---|---|---|
| Concurrent safe-mode compiles in one JVM report false "Cannot refer to ... from safe code" (shared state in `SafeRefs.checker`); it can stick in a long-lived sbt server (`sbt shutdown`) | [#27737](https://github.com/scala/scala3/issues/27737) | one compile at a time | `build.sbt` `Tags.limit` |
| `CaptureOps.boxDeeply` crashes on an inline by-name wrapper | [#26783](https://github.com/scala/scala3/issues/26783), fixed on main | non-inline facades | `orca.concurrency` (`useInScope`, `releaseAfterScope`) |
| An inline argument's proxy loses its captures ("Found `X^{fs}`, Required `X`") | [#27736](https://github.com/scala/scala3/issues/27736) | `discard` is non-inline; on a capturing value use a named `val` instead of `pipe`/`tap` | `prelude` |
| A zero-field case class pattern (`case A() =>`) fails capture checking | [#27735](https://github.com/scala/scala3/issues/27735) | type pattern `case _: (A[?] \| B[?])` | `DecodedTurn` |
| `IArray` factories return `IArray^{any}` under strict mutability (on in safe mode and with separation checking) | [#27734](https://github.com/scala/scala3/issues/27734) | build `IArray`s in `trusted` | `prelude.utf8Bytes`, `FileSystem.read*`, `JsonCodec` |
| Plain code naming an `@experimental` capability marker (`assumeSafe`, `ExclusiveCapability`) fails | by design | `captureChecking` import; `@experimental` test class | `exports.scala`, `FlowControl`, `InStage`, `WorkspaceWrite`, `NoTaintCanaryTest` |
| `given f(using h: Host): X^{h}` doesn't parse | [#27733](https://github.com/scala/scala3/issues/27733) | parenthesize: `(X^{h})` | capability companions' `fromHost` |
| `summon` (an inline `x.type` identity) of a given whose result type is a bare capability returns a pure value | [#27832](https://github.com/scala/scala3/issues/27832) | declare a capability given's capture set (`X^{h}`) | capability companions' `fromHost` |
| An enum-case extractor binding a `Host`-taking function fails capture checking, depending on file order | [#27738](https://github.com/scala/scala3/issues/27738) | typed patterns | `AutonomousDrain` |
| tapir's `Schema.derived` and `constValueTuple(...).toList` fail capture checking | — | own `SchemaDerivation` | `orca.json` |
| tapir's `Schema.derived` inlines deprecated `Predef.ArrowAssoc` | — | `-Wconf` for tests | `build.sbt` |
| `maxBy`/`maxByOption`/`minBy`/`minByOption` take a pure function (standard library) | by design | `map` to `(value, key)` pairs, then `maxByOption(_._2)` | `SetupPreflight` |

#### Waiting on Ox

Revisit when Ox changes:

- **Ox is capture-checked**
  ([softwaremill/ox#469](https://github.com/softwaremill/ox/issues/469)):
  drop `unsafeAssumePure` in `concurrency.actor`; rule 3 becomes checkable
  for forks.
- **Safe code may reference Ox** (Ox compiled in safe mode, or its API
  `@assumeSafe`): remove the forwarders in `orca.concurrency` and the
  prelude's `either`, `catching`, `ok` and `orThrow`; `ox.either` brings back
  the nesting check.

## The stage-bound runtime

The flow runtime is specified in [ADR 0018](adr/0018-stage-bound-flow-runtime.md) —
read it before touching `stage`, the progress log, or sessions. The invariants
most easily broken:

- **Capability gating.** `FlowContext` (reads + emit; thread-safe) is not a
  capability, so forks receive it freely. Three compile-time capabilities gate
  flow-level side effects (starting stages, LLM runs, workspace writes),
  separate from `trusted`'s capabilities and `Host`: `FlowControl` (authority to start a stage; thread-affine;
  unrelated to `FlowContext` — `flow` provides both, and a stage-starting
  helper takes `(using FlowContext, FlowControl)`), and a SPLIT pair of
  stage-bound capability tokens (both in `tools`, `package orca`) — `InStage`,
  the SHARED half (`caps.SharedCapability`, fork-capturable): every `agent.*.run` /
  `FlowSession.run` (spend tokens, drive an agent) takes `(using InStage)`,
  and it is safe to capture into a `fork` (the reviewer fan-out's shared
  `InStage` capture is load-bearing); and `WorkspaceWrite`, the EXCLUSIVE half
  (`caps.ExclusiveCapability`, fork-opaque): every git write, `fs.write`, `gh`
  write, and progress-log write takes `(using WorkspaceWrite)`, and it must NOT
  cross a `fork` boundary (two concurrent forks racing on the same git index or
  progress log is exactly what this is meant to catch — ADR 0018 §6). A helper that does
  both (e.g. the lifecycle's `freshRun`, which names the branch via the cheap
  model AND performs the setup git writes) takes BOTH; `stage.scala`'s
  `recordAndCommit` instead mints its own tokens through the `RuntimeInStage`
  door. Only a `stage` body mints — and is handed both tokens together. Don't relax
  this: production mints go through `orca.RuntimeInStage.token()` /
  `orca.RuntimeInStage.workspaceToken()`, the single named door (a grep for
  `RuntimeInStage` is the whole whitelist of privileged callers);
  `InStage.unsafe` / `WorkspaceWrite.unsafe` themselves are called only by
  `RuntimeInStage` and tests. Don't call either `unsafe` directly outside that
  door, and don't drop a `(using InStage)` / `(using WorkspaceWrite)` to "make
  it compile" — thread it up to the nearest stage. `orcacaps.InStageNegativeTest`
  pins that a workspace mutation outside a stage fails to compile with the
  `WorkspaceWrite` message and an LLM run outside a stage fails to compile with
  the (distinct) `InStage` message.

  **Capture-checking status:** enforcement of the fork-boundary rule is per
  compilation unit and currently opt-in. The separation rejection fires only
  in files carrying the `captureChecking`/`separationChecking` language
  imports *and* only where a local holding the fork thunks is typed with the
  impure `() => T` element type: that widening hides the token, so the
  rejection fires there, not at the combinator. The production sites are the
  reviewer fan-outs of `ReviewLoop` and `reviewOnce`, whose thunk lists are
  typed this way (pinned by `CcNegativeCompileTest`). Everywhere else — user
  flow scripts, examples, the rest of orca — the rule is enforced at runtime only: a `WorkspaceWrite` is bound to
  the thread that minted it, and every gated write calls
  `WorkspaceWrite.check`, which throws off that thread (the `FlowControl`/`stage`
  surface has its own R12 owner-thread assert). A new gated write must call
  `check` first. Ox itself is not yet capture-checked
  ([softwaremill/ox#469](https://github.com/softwaremill/ox/issues/469)); once
  it is, rejection moves to `ox.fork` directly.

- **Progress log + recovery.** A run commits `.orca/runs/<key>.progress.json`
  (`RunKey`, the prompt hash — so the path is branch-independent) with one entry
  per completed stage; a later attempt replays recorded entries and skips them. The header is untrusted on
  load — its refs are typed, so a malformed one fails to decode (the log reads
  as corrupt), and `orca.progress.RecoveryCheck` validates the rest
  (prompt-hash match, protected-branch refusal) before any destructive git op.

- **Sessions.** `AgentBackend.sessions: SessionSupport[B]` is one final class
  built from two per-backend choices: durability —
  `SessionSupport.ephemeral(scheme)` (nothing survives a process restart; no
  backend uses it today) or `SessionSupport.durable(scheme, probe)` (all
  backends — sessions outlive the process, including across a restart; pi's
  live in `.orca/cache/pi-sessions/<id>/` and are probed for a `*.jsonl` whose
  transcript header pi's `--continue` accepts for the workDir, within the
  30-day retention (`PiSessionStore.resumable`, shared with the shell's resume);
  opencode persists sessions in its own global on-disk store independent of
  orca's per-run `opencode serve` process, so a fresh server spawned after a
  kill/restart resumes a committed `resumeWireId` the same way the file-probed
  backends do, live-verified 2026-07-08; antigravity's probe looks the id up
  in `agy conversations list`, agy's store for every directory) — and the
  `IdScheme`: `ClientClaimed`
  (claude/pi/grok — the client id IS the wire id, put on the wire at spawn) or
  `ServerMinted` (codex/gemini/antigravity/opencode — the server mints the wire id, learned
  from the protocol and registered after the turn). `Agent` is a final class
  over one `AgentBackend` instance; its `dispatchFor` / `resumeWireId` /
  `rehydrateResumeWireId` read that backend's `sessions`, and every builder
  (`withModel`, `withReadOnly`, `claude.withNetworkTools`, …) returns a
  sibling on the same backend, so siblings share sessions, the close latch
  and enforcement notices. Per-backend knowledge (cheap tier, model ids) lives
  on the backend or in its `*Agents` object as extensions; tests fake an
  agent through a scripted `AgentBackend` (`ScriptedBackend` + `TestAgent`).
  `SessionId[B]` (the client-side handle) is split from `WireSessionId[B]`
  (what actually goes on the wire) — `SessionId#onWire` is the only
  client→wire crossing. `SessionSupport.dispatchFor` is the one fresh-vs-resume
  decision, read by both the prompt side (`FlowSession`) and the argv side
  (`AgentBackend` resolves once per call and hands it to the notice and the
  spawn): `Fresh(claim)`, on which the flow re-seeds, or `Resume(wireId,
  origin)`. A rehydrated wire id is probed on first ask and then confirmed —
  kept as `EarlierAttempt`, or dropped so the re-seeded turn's commit records
  its new id; an id this attempt committed is `ThisAttempt` and not probed. A
  `ClientClaimed` backend holding the conversation under the client's own id
  with nothing recorded (an attempt interrupted during a session's first turn)
  resumes as `EarlierAttempt` rather than re-claiming the id — claude and grok
  refuse an id they already hold. An `EarlierAttempt` conversation is told once,
  on its first turn here, that the tree holds only what earlier stages
  committed — the re-seeded case needs no telling, its preamble already says
  so.

  The user surface is three rungs (docs, "Talking to agents"): `agent.run` (one-shot)
  / `agent.chat()` (ephemeral `Chat`, fork-safe, `InStage`-only) /
  `agent.session(name, seed)` (durable `FlowSession`, flow-thread-only
  — the owner-thread assert on every `FlowSession` turn enforces it at runtime, and
  the raw session-threading doors are `private[orca]` — `Agent.runText` and
  the `AgentCall` modes' `runWithSession` — so ephemeral continuation is only
  reachable through a `Chat` handle).
  Agent/conversation safety comes from bundling, not from types a flow
  script combines: `Chat`, `FlowSession` and `WithChat` carry their agent and
  conversation from creation, and every way to pair them (`Chat`'s
  constructor, `Agent.chat(continueFrom)`, `WithChat`'s `apply`/`copy`,
  `SessionId`, `WireSessionId`) is `private[orca]` or narrower.
  `Chat.withAgent` swaps in a variant of the chat's agent and refuses one on
  another backend instance. An adopted chat refuses a turn
  while `dispatchFor` says `Fresh` (ADR 0018, amendment 2026-09-24).

  Sessions have explicit identity: `agent.session(name, seed)` keys an
  `orca.sessions.SessionRecord` by `orca.agents.SessionKey(name, stage)`. `name`
  is the role; `stage` is an `orca.StagePath` — `FlowBody`, or the `Stage`
  the mint sits in — taken from `StageFrames` rather than supplied by the
  author. Two stages therefore cannot name one
  session, and a per-task loop needs no per-task label. The whole key reaches
  `OrcaEvent.SessionCommitted`, the run's event log and the shell's session
  picker.
  Identity and label are separate here: `SessionKey.describe` renders a key for
  the run's own diagnostics (a stage path displays with `#0` suffixes), and a
  session reads to a person as its bare `name` — `SessionNaming.displayName` is
  the single home of that. A row's `(stage: ...)` segment is a DIFFERENT field,
  the stage the session was last active in, so `SessionPicker.mintedInTag`
  appends the minting stage to exactly those rows two lineages would otherwise
  share, and `orca continue --list` gives it a column. `SessionIndex` groups
  sessions into lineages keyed by `(workDir, branch, agent, minted key)`, and
  `orca continue <selector>` matches a `--list` id (`SessionRef`: the attempt id
  and the session's position among the attempt's sessions), a session name or a recorded
  branch. Neither half of a `SessionKey` is
  hashed or turned into a filename, and only `name` is validated (non-empty).
  Reordering or skipping *other* `session(...)` calls between attempts doesn't
  re-key this one; renaming the stage a mint sits in does. Minting one name
  twice in one stage throws (`FlowControl.claimSessionKey`, the only door that
  MINTS a key — `SessionRecord.key` rebuilds one from persisted halves, and
  `RecordedSession.minted` reads one back from the event log); re-minting on resume is the reuse path, since only
  this execution's keys are tracked. For a mint inside a stage that check is
  sound because a stage body is all-or-nothing: two mints of one name in one
  stage both execute or neither does. The flow body offers no such guarantee —
  two mutually exclusive mints there are never both claimed — which costs the
  warning, not correctness.

  Records live in the run's event log, `.orca/cache/runs/<key>/events.jsonl`,
  as `SessionMinted` and `SessionWireId` events (`orca.sessions.SessionStore`,
  implemented by `orca.runlog.RunEventLog`; ADR 0025), under the same `RunKey`
  as the progress log, NOT in the progress log itself: a backend session id is
  a machine-local handle, and the
  committed log is erased back to the last stage commit by the failure
  teardown's `git reset --hard` — which is exactly the stage a resume re-runs,
  so a record in the log could never be read back. The cache survives that
  reset, its `git clean -fd`, and the resume-time stash, and follows the
  directory a `--worktree` run happens in. A missing or unreadable file costs
  nothing but a re-seed. `teardownSuccess` appends `RunSucceeded`, and the
  session store ignores everything before the last one, so a later run of the
  same prompt opens fresh conversations.

  A mint sits wherever the session is used — inside the driving stage, or above
  the stages that share it. What R22 blocks is one specific route out of a
  stage: `FlowSession` has no `JsonData`, so it cannot be a stage's result. A
  handle stashed in an in-memory `var` in stage A and read in stage B still
  compiles, and fails loudly with `NoSuchElementException` on the resume that
  skips A.
  When `agent.session(name, seed)` reuses a record, it hands the record's
  resume wire id to that agent (`rehydrateResumeWireId`), so the session's
  first turn this attempt probes and resumes it. Each record also carries the
  minting agent's `backend` tag; a reuse by an agent with a different tag
  mints fresh. The tag is a typed `BackendTag`: a store holding an unknown one
  fails to decode and reads as empty.

- **Tool enforcement.** `AgentConfig.tools: ToolSet`
  (ReadOnly/NetworkOnly/Full/NoTools) and `autoApprove: AutoApprove`
  (All/Only) request a restriction, but each backend enforces it differently.
  `AgentBackend.enforcementCell(tools, autoApprove, dispatch)` answers with the
  guarantee actually achieved plus the reason — see `Enforcement`'s scaladoc for what the levels mean.

  The block below is RENDERED — a fresh-turn table, then the resumed turns that
  differ — by `runner/src/test/scala/orca/runner/EnforcementTableTest.scala`,
  which walks the full (backend × ToolSet × AutoApprove × dispatch) product.
  Don't hand-edit it: when the test fails, paste the block it prints.

  | tools, approve         | ClaudeCode | Codex         | Opencode | Pi         | Gemini     | Grok       | Antigravity |
  |------------------------|------------|---------------|----------|------------|------------|------------|-------------|
  | ReadOnly, *            | Hard       | Hard          | Hard     | Hard       | PromptOnly | Hard       | PromptOnly  |
  | NetworkOnly, *         | Hard       | PromptOnly    | Hard     | PromptOnly | PromptOnly | Hard       | PromptOnly  |
  | Full, All              | Hard       | Hard          | Ignored  | Ignored    | Hard       | Hard       | Hard        |
  | Full, Only(_) / Only() | Hard       | SandboxApprox | Ignored  | Ignored    | Ignored    | Ignored    | Ignored     |
  | NoTools, *             | Hard       | PromptOnly    | Hard     | Hard       | PromptOnly | PromptOnly | PromptOnly  |

  A resumed turn is classified the same, except:
  - Codex, Full, Only(_) / Only(): Ignored, not SandboxApprox

  Per-cell rationale lives in each backend's `*Args.enforcementCell`, with the
  CLI version and date of any probe behind it. A turn that asks for a
  restriction its backend can't apply mechanically gets an `EnforcementNotice`
  — see that class for what it says and how often.

  The table answers how strongly a tier's gate is held, not what the tier
  GRANTS. For `NetworkOnly` the grant is per-backend, and this list is
  hand-maintained — nothing renders or checks it:

  - claude: `WebFetch`/`WebSearch` (`ClaudeArgs.DefaultNetworkTools`; a flow
    can substitute its own via `claude.withNetworkTools(...)`) on `--tools` AND
    on `--allowedTools` — `--tools` only advertises, so a name missing from the
    approval flag comes back as a failed call. Plus the host-served GitHub
    issue/PR read (`GitHubMcpServer`).
  - codex: `network_access=true` inside the `workspace-write` sandbox — codex
    has no read-only-with-network sandbox.
  - gemini: `web_fetch` pre-approved through `--allowed-tools`.
  - opencode: `webfetch` and `websearch`, allowed by the session's permission
    rules after denying every tool.
  - pi: `bash` — pi has no web tool, and `bash` also writes.
  - grok: web search, and `WebFetch` approved through `--allow`.
  - antigravity: `search_web` — no deny rule blocks it, so `ReadOnly` grants
    it too.

- **Turn events.** The event grammar (message boundaries, `Option` tool
  names) is specified on `TurnEvent`'s scaladoc and pinned per backend
  by `TurnEventConformance` assertions in each module's tests.

- **Listener contract.** A listener that throws is logged at ERROR (with its
  stack) and announced once on stderr, then quarantined — permanently
  excluded from dispatch for the rest of the run. The remaining listeners
  still see every event and the flow itself always survives; see
  `EventDispatcher`. This holds only for work done on the calling thread: a
  listener backed by an Ox actor uses `ask`, never `tell` (a throw in a `tell`
  ends the actor's scope — the run).

## What a run writes to disk

The authoritative map of every file orca creates during a run or a shell
session. Settings and user-authored files (`settings.properties`, `flows/`,
`reviewers/`) are not listed. `<key>` is a `RunKey` (first 12 hex chars of
SHA-256(user prompt)); `<id>` is an `AttemptId` (`<startedAt epoch ms>-<pid>`) —
see "Persisted-state vocabulary" below for what a run and an attempt are.
`OrcaDir` owns every path under `.orca/`. Every whole-file JSON document is read
and written through `orca.json.JsonFile`, and every whole-file write replaces an
`OrcaDir.OrcaFile` atomically.

Three location classes decide what survives:

- **Committed** (`.orca/runs/`): force-added and committed with each stage,
  so a resume on another checkout finds it. Failure teardown's `git reset
  --hard` keeps only the committed version.
- **Machine-local cache** (`.orca/cache/`): self-ignored (`.gitignore` = `*`,
  plus `CACHEDIR.TAG`), so it survives `reset --hard`, `clean -fd` and the
  resume-time `stash push -u`, and is lost on a fresh clone. Safe to delete.
- **Worktrees** (`.orca/worktrees/`): self-ignored but NOT tagged as a cache —
  a checkout there holds unmerged work.

| Path | Class | Holds | Written by | Read by | Removed by |
|---|---|---|---|---|---|
| `.orca/runs/<key>.progress.json` | committed | `ProgressLog`: header (branches, `branchMode`, `startingCommit`, `userPrompt`, `flow`, `prReadiness`), one `StageEntry` per completed stage (`id` as `StagePath` segments, `resultJson`), `published` | `ProgressStore` (`FlowLifecycle.freshRun`, `stage.scala`'s `recordAndCommit`, `recordOpenedPr`) | `stage.scala`'s `resumeFrom`, `RecoveryCheck`, `FlowLifecycle`, shell `ResumeDetector` (header) | success teardown, in a final commit |
| `.orca/cache/runs/<key>/events.jsonl` | cache | the run's append-only `RunEvent` log, one JSON line per event: `AttemptStarted`, `BranchBound`, `StageStarted`/`StageEnded`, `SessionMinted`/`SessionWireId` (session records), `FindingsNumbered`, `SessionCommitted`, `Turn` (token usage and cost), `RunSucceeded`, `AttemptFinished`; a public format, documented in docs/using/output-and-files.md | `RunEventLog`: the run's `SessionStore`, its `FindingCounter` and an `OrcaListener` | `RunEventLog` at attempt start (session records and the finding count after the last `RunSucceeded`), shell `ContinuableAttempts` → session picker / `orca continue` (attempts with no session are left out), people and scripts | pruning at attempt start, by run directory: never the current run or one with a `SessionMinted` after its last `RunSucceeded`; else newest 20 runs with a session ∪ newest 20 of any kind |
| `.orca/cache/runs/<key>/<id>.trace.log` (+ `.trace.1.log`) | cache | DEBUG trace of logger `orca`: prompts, agent output, tool calls; 4 MB roll | `OrcaLog` | people (path in the banner and in `AttemptStarted.trace`) | pruned with its run directory; across all run directories, all but the newest 40 attempts' traces at attempt start |
| `.orca/cache/flow.lock` | cache | an OS file lock, held for the run; holder pid | `FlowLock` | `FlowLock` on contention | never; the OS releases the lock when the holder exits |
| `.orca/cache/worktree-<key>.lock` (main checkout) | cache | an OS file lock, held while the worktree is resolved; holder pid | `FlowLock` | `FlowLock` on contention | never; the OS releases the lock when the holder exits |
| `.orca/cache/pi-sessions/<session id>/` | cache | pi's own `--session-dir` transcripts | pi | `PiSessionStore` (resume probe), shell pi resume | `PiSessionStore.prune` after 30 days untouched |
| `.orca/cache/lint-*.txt` | cache | lint output too large to inline in a prompt | `Lint` | the summarising agent | `lint`'s `finally` |
| `.orca/cache/.<file>.<uuid>.tmp` | cache | in-flight temp of an `OrcaFile` replace of a committed file (progress log, settings), staged in the cache so it is never committed | `OrcaDir.OrcaFile` | — | the rename that completes the write |
| `.orca/worktrees/<key>/` (+ branch `orca-worktree-<key>`) | worktrees | a `--worktree` run's checkout, with its own `.orca/` inside | `WorktreeRun` | `WorktreeScan` (shell) | never — see the docs, "Branches, resume and worktrees" |
| `<workDir>/.gemini/settings.json` | user tree | an `mcpServers.orca` entry for one interactive gemini turn | `GeminiSettings` | gemini | restored at turn end, and a stale entry from a crash dropped at the next interactive turn; a `.gemini/` orca created is removed when left empty |
| `<workDir>/.agents/mcp_config.json` | user tree | an `mcpServers.orca` entry for one interactive antigravity turn on `ToolSet.Full` | `AntigravityMcpConfig` | agy | as `.gemini/settings.json` above; a `.agents/` orca created is removed when left empty |
| `$TMPDIR/orca-*` (system prompts, claude MCP config, codex schema, pi extension) | temp | per-turn IPC files handed to a CLI on argv | each backend | the CLI | turn end |
| `$TMPDIR/orca-authoring-<n>/` | temp | the authoring flow's sandbox repo; `.orca/cache/orca-api-<version>/` inside holds the bundled docs + example flows (+ `fork-source/`) | `AuthoringSandbox`, `FlowAuthoring` | the coding agent | success or cancel; kept on failure, and nothing else prunes it |
| `$XDG_CACHE_HOME/orca/shell/<version>/flows/<content hash>/` | XDG cache | built-in flows extracted from the jar | `BuiltInFlows` | `FlowCatalog`, scala-cli | never; nothing prunes older versions or hashes |
| `$XDG_CACHE_HOME/orca/shell/workspace/` | XDG cache | scala-cli `--workspace` build state | scala-cli | scala-cli | never; nothing prunes it |

Why the resume state is two files: the log must be committed (resume from the
pushed branch), while a backend session id is a machine-local handle, and a
record written inside a failing stage would be erased by that stage's `reset
--hard` — so records live in the cache under the same key (ADR 0018, 2026-09-18
amendment). Why one event log holds the session records, the shell's attempt
data and the cost: one file per run links every attempt to its run, has one
lifecycle and one pruning rule, and gives scripts a run's cost from one file
(ADR 0025).

## Testing approach

Build/test/format commands and the gated integration suites are in
[CONTRIBUTING.md](CONTRIBUTING.md). Unit tests use in-memory fakes
(`StubCliRunner` / `SpawnStubCliRunner`, `FakeAgent`,
`FakePipedCliProcess`, `TestFlowContext` / `TestFlowControl`) and the shared
`orca.testkit` fixtures — `TestAgent` (a real `Agent` over a
`ScriptedBackend`), the `GitRepo` temp repo, `StubGitHubTool` (every `gh`
endpoint refusing, override the ones a suite reaches) and `PushlessGit` (the
real git with the remote-facing calls stubbed) — published via `tools %
test->test`; no network, no real filesystem outside `os.temp.dir()`.

### Debugging backend breakage

The coding-agent CLIs auto-update and have broken wire behavior before
(claude 2.1.207 rejected schemas declaring `$schema: …/2020-12` and began
surfacing `--json-schema` output as a visible `StructuredOutput` tool call).
When a flow breaks with no orca change, suspect the CLI first: reproduce
with a direct probe (e.g.
`claude -p "…" --model haiku --json-schema '…'`) before touching orca code,
then fix at the seam (`JsonSchemas.strict`, the backend's decoder)
with a test pinning the observed wire shape.

### Iterating quickly

- In sbt 2, plain `sbt <cmd>` is a client that attaches to a persistent
  background sbt server (starting one if none is running). That server keeps
  the Java and environment it was started with (JDK, `JAVA_HOME`, direnv vars,
  `ORCA_INTEGRATION`), so if it was started from a different environment, run
  `sbt shutdown` first, or use `sbt --server <cmd>` for a one-off sbt in the
  foreground. Pass several commands as one argument, joined with `;`
  (`sbt "publishLocal ; shell/testOnly ..."`): the client doesn't accept them
  as separate arguments.
- `sbt ~test` re-runs tests on save.
- Don't run `clean`. The incremental build is reliable and nothing here is
  known to go stale; a profiled run lost 49 minutes to 13
  `clean compile Test/compile test` cycles at 228 s each, against ~65 s for
  the same work incrementally.
- `sbt test` is what `.orca/settings.properties` configures — use it while
  iterating (in sbt 2 it only reruns the tests affected by changes; `sbt
  testFull` runs all of them), and keep the `ORCA_INTEGRATION=1` suites
  (CONTRIBUTING.md), which shell out to real CLIs, for final verification.
- For capture-checking experiments, take flow's test classpath once with
  `CP=$(sbt --server -batch -error "print flow/Test/dependencyClasspathFiles" | sed -n 's/^\* //p' | paste -sd: -)`, then
  compile fixtures directly with
  `java -cp "$CP" dotty.tools.dotc.Main -classpath "$CP" -d out Fixture.scala`.
  Verify CC enforcement claims this way — empirically, against the pinned
  compiler — before editing docs or wrappers.
- Metals MCP is configured (`.metals/mcp.json`), so AI-assisted tooling can
  query real type info across modules.

## Conventions

### Scala style

- Load the `direct-style-scala` skill before writing, modifying or reviewing
  Scala, subagents included.
- Braceless syntax; explicit return types on every public member.
- Remove mutable state first: use a fork's return value, a fold, or state a
  channel or scope already holds. No class-level `var`s outside an Ox actor's
  state. Mutable state whose updates also write to the terminal or files lives
  in an actor; other mutable state stays in method bodies, or, when shared
  across threads, in an `AtomicReference` over an immutable value updated by a
  pure function (`CostTracker`, `DeniedToolTracker`) — `orca.concurrency.Ref` in safe
  modules. Safe mode rejects `var` fields outside `caps.Stateful`/`caps.Mutable`
  classes, so there an actor's state, and state confined to one thread
  (`StageFrames`), is a `Ref` too: a `Mutable` field would count as a stored
  capability, and `Mutable` has no atomic update. Keeping safe code off
  `java.util.concurrent` and mutable collections is review policy: safe mode
  still accepts `@volatile`, `synchronized`, `AtomicReference(0)` (without
  `new`) and `java.util.ArrayList()`.
- Before adding mutable state (a `var`, a mutable collection, an
  `AtomicReference` or an `orca.concurrency.Ref` field), have one agent
  research the alternatives and a second critique the recommendation;
  `.orca/reviewers/orca.md` says what the result must record.
- Opaque-type aliases for domain string labels (e.g. `Title`, `SessionId`).
- Recoverable failures return `Either[E, T]` where `E <: OrcaFlowException`;
  system failures throw. Use Ox's `.orThrow` at the call site when the
  failure case is genuinely unexpected.

### Code style

- Use proper packaging — related functionality lives in one package.
- A comment must earn its place: keep it succinct and include only what a
  competent reader can't get from the code, names, or signature — a non-obvious
  *why*, an invariant, or a side effect the types can't express. Don't restate
  the README, neighbouring comments, or the obvious, and don't narrate the next
  line. Default to fewer words; delete a sentence that adds nothing rather than
  rewording it.
- Scaladoc describes contract and intent; implementation notes go in inline
  `//` comments alongside the code.
- Comments state present-tense facts about how the code works now — never
  change history ("X no longer does Y").
- Don't explain Scala 3 mechanics (`@implicitNotFound`, sealed traits, given
  resolution, import semantics) in comments — assume the reader knows the
  language. Naming a mechanism is fine; teaching it is noise.
  Project-specific constraints and verified compiler-version-specific
  behavior do belong.
- Never cite development-plan labels (epic/finding numbers) in comments —
  plans are deleted after execution. Cite ADRs, code, or state the fact
  inline.
- Tests target exactly one scenario each.

### Built-in flows

- `flows/*.sc` are examples users read and fork, so keep each one short: its
  stages, their order and its decisions visible at a glance.
- Move logic that is generic, or that isn't the flow's own shape, into the
  library: parsing, rendering, reviewer selection, host resolution, prompt
  assembly, retry policies. A flow keeps only what makes it that flow.
- Prefer a library helper used by one flow over 30 lines in a script; prefer
  the script when the code *is* the flow's shape (the stage sequence).

### Review vocabulary

Words for the review loop, used the same way in identifiers, prompt text,
screen output and the PR body:

- **finding** (`ReviewFinding`, `ReviewResult.findings`) — one problem a
  reviewer, the lint gate or a `ReviewCheck` reported. `issue` is not a
  synonym: in this codebase it means a GitHub issue (`orca.tools.Issue`,
  `IssueHandle`).
- **declined** (`FixOutcome.declined`, `OpenReason.Declined`) — the fixer
  refused a finding that is real but that it can't fix here, giving a
  reason. It names one way a finding stays open, not the set of
  everything that does.
- **out of scope** / **follow-up** (`ScopeRulings.followUp`,
  `OpenReason.OutOfScope`) — the scope arbiter (`ScopeArbiter`), triaging a
  round's new reviewer findings before the fix turn as the project's
  maintainer, put a finding in the backlog instead of fixing it before merge.
  An open finding, final: never handed to the fixer, and listed in its own
  "Follow-ups" PR section.
- **not a problem** (`FixOutcome.notAProblem`, `ScopeRulings.drop`,
  `RejectedFinding`, `ReviewOutcome.notAProblem`) — the fixer judged a finding
  wrong, or the scope arbiter closed it before the fixer saw it: a duplicate,
  wrong, or not worth a follow-up. Resolved, so not an open finding and never in
  the PR; later rounds' reviewers are shown it and may report it again by its
  id, and the verdict on that report replaces the rejection. A lint or check
  finding the fixer rejects is never one of these: it stays open
  (`OpenReason.NotAProblemButFailing`) until that gate runs again, as each gate
  run replaces what the gate reported before.
- **open finding** (`OpenFinding`, `ReviewOutcome.openFindings`) — a finding
  the run ends without resolving, paired with an `OpenReason`: declined, out of
  scope, never reported on by the fixer, past the round cap, still failing lint
  or a check after its fix turn, failing lint or a check the fixer judged not a
  problem, or recorded by a flow itself (`OpenFinding.custom`).
  Identified by its `FindingId` (`F<n>`, counted across the whole run by
  `FindingCounter`), never by its title. This is what `reviewThenFix` and
  `reviewAndFixLoop` leave open, what later rounds' reviewers are shown (except
  the findings of gates that run again), and what the PR body and the run output
  list under "Open review findings" and "Follow-ups". A review that could not run at all is
  `ReviewOutcome.skipped`, not an open finding.
- **review outcome** (`ReviewOutcome`) — what `reviewThenFix` and
  `reviewAndFixLoop` return: the open findings, the not-a-problem ones, and
  whether the review was skipped. A value of this type is named after the
  review (`review`, `taskReviews`, `priorReviews`), not after its open findings.

Don't name the open set after one of its reasons: any such name misreports the
others. `OpenReason` is where the distinction lives — its `describe` is the only
place each reason's prose is written, so a test asserts the case, not the
sentence.

Dated records — an ADR's `Amendment (date)`, `docs/plans/*`, `docs/research/*` —
keep the words that were current when they were written. Rename in the code and
in undated prose; leave a dated record alone.

### Persisted-state vocabulary

Two units, used the same way in identifiers, file names, screen output and
prose:

- **run** — one prompt's flow execution across every process that resumes it.
  Keyed by `RunKey`, the 12-hex prefix of SHA-256(prompt). A run owns one
  feature branch, one progress log (`.orca/runs/<key>.progress.json`), one
  event log (`.orca/cache/runs/<key>/events.jsonl`) and, under `--worktree`,
  one checkout. It ends at success teardown, which removes the progress log and
  appends `RunSucceeded` to the event log. "Resume interrupted run" resumes a
  run.
- **attempt** — one process: one `orca run`, one `flow(...)` call. Keyed by
  `AttemptId` (`<startedAt ms>-<pid>`). An attempt owns its events in the
  run's event log (each line's `attempt` field) and one trace log
  (`.orca/cache/runs/<key>/<id>.trace.log`). A fresh attempt starts a run; a
  resumed attempt continues one. `orca continue` picks a session out of the
  event log.

A **plan task** (`orca.plan.Task`) is a flow-author concept and names none of
these files. Never call a process a run.

The user's input text is the **prompt**, and a stack command (`format`, `lint`,
`test`) is a **gate**; "task" names only a plan task.

### Backend vocabulary

Words for talking to a coding agent, from the outside in:

- **call** — one `agent.run` / `session.run` / `chat.run`. A retry stays inside
  the call. The review loop's "fix turn" (`maxFixTurns` counts them) is the
  coder's pass over one round's findings: one call.
- **turn** — one exchange with the agent that reaches the model: a prompt sent,
  events streamed back, one outcome. A retry that reaches the model is a new
  turn (`UnpricedTurn.turn` counts them). `AgentBackend.open` returns one as a
  `LiveTurn`.
- **message** — one assistant message inside a turn, closed by
  `TurnEvent.AssistantMessageEnd` and shown as one `OrcaEvent.AssistantMessage`.
  The message grammar is on `TurnEvent`'s scaladoc.
- **decoder** — a backend's wire protocol as a `LineDecoder`: a fold over the
  lines of its stream. `DecodedTurn` runs it and owns the rest of the turn.
- **settle** — a decoder's `Step.Settle`: the turn's outcome (`Settled`) is
  known and later lines are ignored. Only the decoder settles;
  `SessionSupport` *confirms* a rehydrated wire id.
- **conversation** — the history a backend keeps across turns, which a
  session resumes. A `LiveTurn` is not a conversation.
- **dispatch** — `SessionSupport.dispatchFor`'s answer for the next turn:
  `Fresh` opens a conversation, `Resume` continues one. `ResumeOrigin` says
  whether this attempt (`ThisAttempt`) or an earlier one (`EarlierAttempt`)
  opened it.
- **client id** (`SessionId`) — orca's own handle for a session, stable across
  attempts. **wire id** (`WireSessionId`) — the id the backend knows the
  conversation by; `SessionId#onWire` is the only crossing.
- **`IdScheme`** — how wire ids come to be: `ClientClaimed` (the client id is
  the wire id) or `ServerMinted` (the backend mints it on the first turn).
- **conversation key** (`OrcaEvent.conversationKey`) — the wire id, or the
  client id before one is known; the one key turns and sessions join on in
  events and the event log.

A CLI's own "turn" can differ: codex's `turn.completed` ends orca's turn, but
claude's `num_turns` (tool calls + 1) counts something else.

### Review-derived rules

The rules distilled from recurring review findings live in
[`.orca/reviewers/orca.md`](.orca/reviewers/orca.md) — the reviewer orca runs
against every Scala, flow-script, prompt and doc change here, discovered per
[ADR 0023](adr/0023-reviewer-discovery.md). Read it before writing code. Those
rules have no second copy: they change there or not at all.

That file also condenses rules the sections below and above own in full —
comments, capability tokens, `.orca` writes, subprocesses, mutable state,
failure types, listeners, run/backend and review vocabulary, and 0.x
versioning. Change one of those and change the condensed line with it.

### Versioning (0.x)

Orca is 0.x: no backwards compatibility is owed anywhere. The one exception
is the run event log (`RunEvent`), a public format: within one `schema`
number, change it only additively (ADR 0025).

- No default values on domain or persisted fields (case classes that travel
  through `JsonData`, progress-log/event-log types, config records). Every
  call site passes them explicitly — a default silently papers over a call
  site that forgot the field, which is exactly the bug class this rule
  catches.
- Never carry back-compat machinery — no defaulting-old-shape codec configs,
  no dual parse paths, no fixture tests pinned to a prior wire format. Change
  the shape and update every call site instead.
- Comments (see Code style above) never narrate this either: no "was
  previously", "renamed from", "kept for compat" — state what the field/type
  means now, not its history.

### Library

- Tool event sinks take `OrcaListener` (default `OrcaListener.noop`).
- Domain helpers that bundle an LLM brief follow
  [ADR 0010](adr/0010-prompts-and-helpers-convention.md): sibling
  `XxxPrompts` object + `instructions: String = …` parameter.
- Subprocesses launched from a tool **must** capture stderr — go through
  [`effect.Processes`](trusted/src/main/scala/orca/effect/Processes.scala),
  a `CliRunner`, or `QuietProc` in plain modules (runner/shell). os-lib defaults `os.proc(...).call(...)`'s `stderr` to
  `Inherit`, which lets subprocess output bypass the renderer's StatusBar
  and tear the spinner row. `CliRunner.spawnPiped` always pipes stderr, so
  its caller must drain `stderrLines` as well as `stdoutLines`. Raw `os.proc`
  with `os.Inherit` is only for the `shell/` terminal handoffs (editor, flow
  run, agent session) and `TtyProbe`, which inherits the fd it probes.
- Every `spawnPiped` child carries a unique `ORCA_TURN_COOKIE`
  (`orca.subprocess.EnvCookie`). `SubprocessSpawn.open` registers `EnvCookieSweep`
  with the turn scope, so at turn end it asks the process's `survivors()` (a
  `/proc/*/environ` scan) for what carries the agent's cookie and REPORTS what is still
  running — the backstop for work an
  agent detached from orca's process tree, which no parent-link teardown can
  reach. opencode's turns spawn nothing (they run on the per-run server), so
  they are not swept; the server's cookie is swept when the server stops.
  Report-only unless `ORCA_SWEEP_KILL=1`; Linux only, and
  silently inert elsewhere (nothing to act on, so nothing is said).
- Any filesystem write under `.orca/` **must** go through `OrcaDir`, which
  refuses a symlinked directory from `.orca` down (lstat, no-follow) before
  creating or writing through it — a committed symlink (git mode 120000)
  would otherwise redirect orca's writes outside the working tree, since orca
  runs flows against arbitrary cloned repos. A whole-file write takes an
  `OrcaDir.OrcaFile` (only `OrcaDir` creates one) and its `replace`, whose
  rename replaces a leaf symlink instead of following it. Other writes (appends,
  lock files) go inside a directory an `OrcaDir.ensure*` accessor returned, with
  `fs.writeNew` (`CREATE_NEW`, refuses a leaf symlink) over `fs.writeOver`
  (plain modules: `os.write` over `os.write.over`); a lock file opens with
  `NOFOLLOW_LINKS`. The
  check runs at the earliest `.orca` touch (`FlowLock` → `ensureCache`), ahead
  of any mutation.

The `direct-style-scala` plugin codifies the Scala-style bullets; re-reading
its chapters before a non-trivial change is recommended.

## Publishing and local testing

See [CONTRIBUTING.md](CONTRIBUTING.md): `sbt publishLocal` (with a
`~publishLocal` watch loop) installs the modules into `~/.ivy2/local`, and
its "Testing the `orca` CLI with local changes" section has the isolated
scratch-project recipe for running a locally built shell, interactively and
headless.
