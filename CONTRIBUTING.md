# Contributing to Orca

How to build, test, and run a locally modified Orca. Internals, architecture,
and coding conventions live in [AGENTS.md](AGENTS.md); end-user documentation
at [orca.virtuslab.com](https://orca.virtuslab.com), with its source and build
instructions in [`docs/`](docs/README.md). **sbt 2** is needed in addition
to the runtime requirements listed in the README.

## Build and test

```bash
sbt compile                             # build every module
sbt testFull                            # all unit tests across all modules
sbt test                                # only the tests affected by changes since the last run
sbt "flow/test"                         # scope to one module
sbt "flow/testOnly *LintTest"           # scope to one suite
sbt scalafmtAll                         # reformat every source in place
sbt scalafmtCheckAll                    # fail if anything would reformat
sbt doc                                 # scaladoc; CI fails on "Couldn't resolve a member" warnings
```

Extra Scala 3 warnings are enabled (`-Wunused:all`, `-Wvalue-discard`,
`-Wnonunit-statement`). They aren't fatal — fix them before committing
rather than relying on the compiler to block. `sbt ~test` re-runs tests on
save.

The build also loads from a linked `git worktree`: `build.sbt` enables
sbt-git's `useReadableConsoleGit`, without which project load dies in JGit
with `NoWorkTreeException`. Don't remove it. In exchange, project load now
needs a usable `git` on the PATH — with git missing, or refusing the
repository (a `safe.directory` complaint under a bind mount, say), sbt fails
to load rather than carrying on with a fallback version.

## Integration tests (gated)

Some tests shell out to real external tools and skip by default:

```bash
ORCA_INTEGRATION=1 sbt testFull
ORCA_INTEGRATION=1 sbt "claude/testOnly orca.backend.claude.ClaudeIntegrationTest"
ORCA_INTEGRATION=1 sbt "tools/testOnly orca.tools.OsGitHubIntegrationTest"
ORCA_INTEGRATION=1 sbt "publishLocal ; shell/testOnly *BuiltInFlowsCompileTest"
ORCA_INTEGRATION=1 sbt "publishLocal ; runner/testOnly *ScalaCliSmokeTest"
```

sbt 2's `sbt` command is a client of a background sbt server, and tests see
the environment that server was started with: run `sbt shutdown` first, otherwise
the tests won't see `ORCA_INTEGRATION=1`.

| Suite | Needs |
|---|---|
| `{Antigravity,Claude,Codex,Gemini,Grok,Opencode,Pi}IntegrationTest` (one per `orca.backend.<backend>`) | that backend's CLI authenticated |
| `OsGitHubIntegrationTest` | `gh` authenticated |
| `BuiltInFlowsCompileTest`, `FlowAuthoringSmokeTest` | `scala-cli`, and a `publishLocal` in the same sbt invocation |
| `ScalaCliSmokeTest` | the above, plus `claude` authenticated — it starts a real flow |
| `CompileProbeTest` | `scala-cli` |

The other three scala-cli suites link a script against the local Ivy cache, so they
need `publishLocal` in the *same* sbt invocation: the scripts pin that run's
dynver version (runner's suite reads it from `-Dorca.build.version`, shell's
from the version resource the build generates).

CI runs `BuiltInFlowsCompileTest` and `CompileProbeTest` in its own
`flow-scripts` job. The former compiles
every built-in flow as `BuiltInFlows` stages them for a snapshot build — pin rewritten to the
just-published version, `//> using repository ivy2Local` inserted — so an API change that
breaks the flows fails CI instead of shipping. On a release version there is no
rewrite (the flows resolve from Maven Central), so it skips itself.

## Publishing locally

```bash
sbt publishLocal
```

Installs every module into `~/.ivy2/local`: `org.virtuslab::orca` (the runner),
the modules it depends on (`orca-trusted`, `orca-tools`, `orca-flow`,
`orca-lifecycle`, and the backends `orca-{claude,codex,gemini,opencode,pi,grok,antigravity}`),
and `orca-shell`. A flow script with `//> using repository ivy2Local` can then
resolve them. For an
iteration loop, `sbt "~publishLocal"` rebuilds and republishes on every
save.

## Testing the `orca` CLI with local changes

After `sbt publishLocal`, run the shell from the local artifact instead of
the released one. Isolate the config and cache dirs so your real
`~/.config/orca` and wizard state stay untouched; `--workspace` keeps
scala-cli's own `.scala-build`/`.bsp` for this no-input `--dep`+`--main-class`
invocation out of the scratch project, the same fix the `orca` shim applies
(`install.sh`). `--quiet --verbose` is one setting, not two — dropping either
half costs you a wall of `Downloading` lines or a silent exit 1 (ADR 0021).

```bash
version="$(sbt -error "print shell/version" | head -1)"
mkdir -p /tmp/orca-dev/project /tmp/orca-dev/xdg/{config,cache} /tmp/orca-dev/workspace
cd /tmp/orca-dev/project
git init -q 2>/dev/null; git commit -q --allow-empty -m scratch 2>/dev/null; true

XDG_CONFIG_HOME=/tmp/orca-dev/xdg/config XDG_CACHE_HOME=/tmp/orca-dev/xdg/cache \
  scala-cli run --workspace /tmp/orca-dev/workspace --jvm 21 --quiet --verbose \
    --dep "org.virtuslab::orca-shell:$version" \
    --repository ivy2local \
    --main-class orca.shell.Main
```

That starts the interactive shell (first run goes through the wizard). For
the headless CLI, append the subcommand after `--`:

```bash
XDG_CONFIG_HOME=... XDG_CACHE_HOME=... \
  scala-cli run --workspace /tmp/orca-dev/workspace --jvm 21 --quiet --verbose \
    --dep "org.virtuslab::orca-shell:$version" \
    --repository ivy2local \
    --main-class orca.shell.Main -- run implement.sc "your prompt"
```

A snapshot (non-release) version automatically rewrites the built-in flows'
orca dep pin to `$version` and adds `ivy2Local`, and forces the same onto every
other flow, so the flows a run launches also resolve your local build. The
shell reads its version from a resource the build generates, so `sbt shell/run`
knows it too; on a dirty tree that version changes between sbt sessions, so
publish and run in the same one. The initial empty commit matters: some features
(e.g. committing an authored flow) degrade gracefully on a repo with no
commits. Drop the `XDG_*` overrides to test against your real configuration
instead; state persists across runs either way.
