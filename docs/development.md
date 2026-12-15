# Development

This page describes how Orca itself is built. The full material lives in the
repository:
[CONTRIBUTING.md](https://github.com/VirtusLab/orca/blob/master/CONTRIBUTING.md)
has the build, test and local-run recipes,
[AGENTS.md](https://github.com/VirtusLab/orca/blob/master/AGENTS.md) describes
the internals and coding conventions, and
[`adr/`](https://github.com/VirtusLab/orca/tree/master/adr) holds the
architecture decision records.

## Layout

Orca is written in Scala 3. It uses [Ox](https://ox.softwaremill.com/) for
structured concurrency, [tapir](https://tapir.softwaremill.com/)'s schema
model to describe and render JSON Schema (derived by orca's own
`SchemaDerivation`, in `trusted`) and
[jsoniter-scala](https://github.com/plokhotnyuk/jsoniter-scala) for codecs.

The repository is organised into these modules:

```
orca/
├── trusted/    # effect capabilities and their implementations, facades for safe-mode code, JsonData
├── tools/      # tool traits + os-lib-backed impls (git/gh/fs), LLM SPI, session durability, InStage, events, subprocess runner
├── flow/       # stage/display/fail, FlowContext/FlowControl; orca.{plan,review,pr,progress}
├── claude/ codex/ gemini/ opencode/ pi/   # one module per coding-agent backend
├── lifecycle/  # a run's setup, recovery and teardown; --worktree resolution
├── runner/     # flow() entry, DefaultFlowContext/DefaultFlowControl, wiring, terminal UI
├── shell/      # the `orca` CLI's interactive front-end (ADR 0021)
├── flows/      # the built-in flow scripts, bundled into the shell
└── docs/       # this site
```

The modules depend on each other as follows. Each is published as
`orca-<module>`, except `runner`, published as `orca`.

```
trusted (standalone)
tools                               → trusted
  ├── flow                          → tools
  │     └── lifecycle               → tools + flow
  ├── claude / codex / gemini /
  │     opencode / pi               → tools
  ├── runner                        → tools + flow + lifecycle + all five backends
  └── shell                         → runner + lifecycle
```

The user-facing surface is `package orca`: `flow`, the tool and role-agent
accessors, `stage`/`display`/`fail`, `JsonData` and `OrcaArgs`. The flow
module adds `orca.plan`, `orca.review` and `orca.pr`. The stage-bound runtime
is specified in [ADR
0018](https://github.com/VirtusLab/orca/blob/master/adr/0018-stage-bound-flow-runtime.md);
read it before touching `stage`, the progress log or sessions.

## Safe mode

[Safe mode](https://docs.scala-lang.org/scala3/reference/experimental/capture-checking/safe.html)
is a restricted subset of Scala built on capture checking: code may only use
definitions that are themselves safe or explicitly marked `@assumeSafe`.

The main sources of `tools`, `flow`, `lifecycle` and the five backends compile
in safe mode. `trusted` does not: it defines the capabilities and the
`@assumeSafe` facades, and is reviewed by hand; its capability and facade
files are capture-checked. `runner`, `shell`, all tests and flow scripts are
plain Scala.

What this does and does not guarantee is in
[AGENTS.md, "What safe mode guarantees"](https://github.com/VirtusLab/orca/blob/master/AGENTS.md#safe-mode).

Safe code takes a capability only as a `using` parameter; no field holds one.
Capture checking alone would track a stored one (`class GitTool(fs:
FileSystem)` is typed `GitTool^{fs}`), so this rule is a design choice, not
needed for soundness. It keeps each effect in the signature of the method that
performs it (`status()(using FileSystem, Processes)`), rather than hidden in
the receiver's type, which is usually inferred. That is what makes a method's
`using` clause name the capabilities it uses, and a value typed as pure hold
none. It also keeps `^` out of class types: an object holding a capability has
a capture set, so does anything holding that object, and so on up. The costs:
`using` clauses threaded through call chains, probes written as context
functions, and an exception for actor logic built by the call that starts it.

To add a library that safe code needs: safe code may use the library's types
and call methods on values it already holds, but it can't call the library's
entry points (objects, static methods, constructors). Add a capability or an
`@assumeSafe` facade for those in `trusted`, and have it reviewed. A library
used only by `runner` or `shell` needs nothing.

Known compiler issues and their workarounds are listed in AGENTS.md under
[Compiler workarounds](https://github.com/VirtusLab/orca/blob/master/AGENTS.md#compiler-workarounds)
and [Waiting on Ox](https://github.com/VirtusLab/orca/blob/master/AGENTS.md#waiting-on-ox).

## Build and test

Building Orca requires sbt 1.12+ and JDK 21. The commands you will use most
often are:

```bash
sbt compile               # every module
sbt test                  # unit tests; no network, no real CLIs
sbt "flow/testOnly *LintTest"   # one suite
sbt scalafmtAll
sbt publishLocal          # into ~/.ivy2/local, for flows using `//> using repository ivy2Local`
```

Integration suites that shell out to real CLIs are gated behind
`ORCA_INTEGRATION=1`. CI runs the unit tests and compiles every built-in flow
against a locally published build, so an API change that breaks a built-in
flow fails CI. CONTRIBUTING.md has the recipe for running a locally built
`orca` shell against a scratch project.

## Documentation

This site is built with Sphinx from `docs/`; its
[README](https://github.com/VirtusLab/orca/blob/master/docs/README.md) says
how to run it locally. The release process bumps the Orca version in every doc
snippet.
