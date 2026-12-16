# 0026. Safe mode and effect capabilities

Status: Accepted · Date: 2026-12-15
Related: [ADR 0018](0018-stage-bound-flow-runtime.md) (`InStage`,
`WorkspaceWrite`, `FlowControl`: flow-level capabilities, separate from these),
[ADR 0025](0025-run-event-log.md) (the run event log's writer).

## Context

Orca runs coding agents against arbitrary repositories. It writes files, starts
processes, talks to the network and the terminal. Nothing in plain Scala shows
which code does which of these: any method may call `os.write` or `os.proc`.

[Safe mode](https://docs.scala-lang.org/scala3/reference/experimental/capture-checking/safe.html)
(Scala 3, `-language:experimental.safe`) is a restricted subset built on
capture checking: code may reference only definitions that are themselves safe
or marked `@assumeSafe`.

## Decision

### Safe and trusted modules

The main sources of `tools`, `flow`, `lifecycle` and the five backends compile
in safe mode. `runner`, `shell`, all tests and flow scripts are plain Scala.

`trusted` is the only module with `@assumeSafe` (`AssumeSafeScopeTest` pins the
files). It holds the capabilities, the facades over libraries safe code can't
reference, and the effect implementations. It is reviewed, not checked.

The trust boundary is the classpath: safe mode trusts an `@assumeSafe`
definition in any jar, because a definition declares that itself.
`AssumeSafeScopeTest` covers only orca's own sources.

Effect implementations (`QuietProc`, `OsPipedSubProcess`, `JdkHttpClient`,
`CookieScan`) are not `@assumeSafe`, so safe code reaches them only through a
capability (`SafeModeExposureTest`).

### Capabilities

`FileSystem`, `Processes`, `Network`, `Clock`, `Random` and `Terminal`, in
`orca.effect`. Each is a `caps.SharedCapability` whose members perform the
effect. `Host` bundles all six, and each capability's companion derives it from
a `Host` in scope. Each `live` mint is `private[orca]` and not `@assumeSafe`, so
only tests and the entry points (`flow(...)` and the shell's `Main`) create
one; everything below them takes it as `using`, and a flow body gets a `Host`
from `flow(...)`.

### Rules

In safe modules:

1. **A method that performs an effect on the caller's thread takes the
   capability as `(using ...)`**, including when it waits on a handle's own
   I/O. Why: a caller sees from the signature which effects a call performs.
2. **A capability arrives only as a `using` parameter; no field or other
   parameter holds one** (`NoStoredCapabilityTest`). A probe is a context
   function (`... -> FileSystem ?-> Boolean`). Why: capture checking alone
   would track a stored one (`class GitTool(fs: FileSystem)` is typed
   `GitTool^{fs}`), so this rule is a design choice, not needed for soundness.
   It keeps each effect in the signature of the method that performs it
   (`GitTool.pendingChanges()(using FileSystem, Processes)`), rather than
   hidden in the receiver's type, which is usually inferred, so a method's
   `using` clause names every capability it uses. It also keeps `^` out of
   class types: an object holding a capability has a capture set, so does
   anything holding that object, and so on up.
3. **Work that runs later on forks, actors or finalizers is charged at the
   call that starts it.** That call takes the capability beside the
   `Ox`/`ResourceScope` bounding the work (a turn's reader at `open`, MCP tool
   handlers at `start`, the run-log actors at `RunEventLog.start`). Only those
   bodies capture it; actor logic built there may hold it (`RunEventLog`'s
   `ProjectionOwner` and `Appender`). A method that only hands work to them,
   or waits on them, takes nothing. Why: the body runs on its own thread, not
   inside any later call, so the start call is the signature that names its
   effects; the scope bounds how long the body may use the capability.
4. **Leaf code names its exact capabilities. Code that runs an agent or starts
   a stage, and flow-script surface, takes `Host`.** Why: leaf signatures
   stay exact, and code that may reach every effect names one bundle.
5. **A trait's `using` clauses bound every implementation's effects.** Name
   exact capabilities when the effect is the trait's contract: a realistic
   second production implementation would use the same ones (`CliRunner`,
   `FsTool`, `GitTool`). Take `Host` when implementations differ in mechanism
   (`StreamSource`, `AgentBackend.open`). Decide by the implementations that
   exist or are planned, not by fakes; when one needs a capability its trait
   lacks, move the trait to `Host`. Why: under rule 2 an implementation can't
   bring its own capabilities, so the trait's clause is the limit for all of
   them; `Host` is the one bundle that fits any of them.

Capture checking verifies rule 3 for actors, not forks. An
`orca.concurrency.ActorRef` carries its logic's captures, and so does what its
`ask` returns, so a capability an actor holds shows in the type of whatever
holds the actor (`RunEventLog.start` returns `RunEventLog^{clock, fs}`). Ox's
`fork` returns a plain `Fork[T]`, so a capture that outlives its start call is
invisible. An `mcp.Tool`'s type carries its handler's captures up to `start`,
so a tool can't hide a capability on the way there; after `start` they are
untracked like any fork's.

### Untracked by design

- logging: diagnostics only;
- classpath resources (`PromptResource`, `resourceText`): part of the program;
- `currentThread`: reads only the calling thread;
- events (`OrcaListener.onEvent`, `FlowContext.emit`): an in-process hand-off;
  listeners' effects run on actors and forks charged under rule 3;
- in-memory state in a `Ref`: a closure typed as pure may update one.

### What safe mode guarantees

In safe modules, code affects the outside world (files, processes, network,
time, randomness, the terminal) only through a capability it was given: a
method's `using` clause names the capabilities it uses, and a value typed as
pure holds none.

Not covered:

- the untracked items above;
- Ox fork captures (rule 3);
- `@assumeSafe` definitions and the effect implementations in `trusted`,
  which are reviewed, not checked;
- methods called on library values safe code already holds;
- the standard-library effects safe mode accepts (`scala.util.Random`,
  `java.time.Instant.now()`, `scala.util.Properties.envOrNone`). Safe code
  avoids them, except for reading environment variables (`OrcaDebug`,
  `EnvCookieSweep`, `GIT_SSH_COMMAND` in `OsGitTool`).

It stops effects reached by accident; it is not a sandbox.

## Alternatives considered

- **Capabilities stored in fields** (`class GitTool(fs: FileSystem)`).
  Sound under capture checking, but rejected for the reasons under rule 2.
- **Service interfaces as capabilities** (`trait GitTool extends
  caps.SharedCapability`, each implementation capturing its own effects), the
  shape ZIO, Haskell's `effectful` and Effekt use for swappable services.
  Rejected: everything holding such a tool becomes a capability too, so tools
  can't stay in `FlowContext`, which forks share freely. A capture-set type
  parameter (`trait GitTool[C^]`) or abstract member fails to compile on
  3.10.1.
- **A channel and a writer fork for the run-event-log appender**, instead of
  an actor. Ox's `Actor.create` is itself a channel of calls drained by one
  fork, so the two behave the same. The actor is used because its reference
  carries the captured `fs`, while a fork's capture is invisible.

## Consequences

- `using` clauses are threaded through call chains.
- Probes are written as context functions.
- Actor logic built by a charged call is an exception to rule 2, listed in
  `NoStoredCapabilityTest`.
- A library that safe code needs gets a capability or an `@assumeSafe` facade
  in `trusted`, reviewed by hand. Safe code may use the library's types and
  call methods on values it already holds, but not its entry points (objects,
  static methods, constructors). A library used only by `runner` or `shell`
  needs nothing.
- Compiler issues need workarounds; AGENTS.md lists them under "Compiler
  workarounds" and "Waiting on Ox".
