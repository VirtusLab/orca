# Settings

Orca reads its configuration from two `settings.properties` files. Both are
plain `key = value` files, parsed once per
[attempt](../glossary/users.md#flows-and-runs), before Orca changes anything in
the repository:

- `.orca/settings.properties` in the project holds the stack commands, the
  [cleanup](#cleanup) commands and, per role, which agent to use. It is
  committed with the project.
- `~/.config/orca/settings.properties` (or `$XDG_CONFIG_HOME/orca/`; the same
  location is used on macOS) holds agent keys only. It is per user and not
  committed.

A missing global file is fine. However, a file that exists but cannot be read
or parsed, in either place, aborts the run before Orca changes anything in the
repository. Note that a command key (`format`, `lint`, `test`, `cleanup`) in the
global file is also an error: commands belong to the project.

## Stack commands

The keys `format`, `lint` and `test` describe the project's stack. Each of them
is a **gate**: a command the review loop can run over the change. The value is
a single shell command, which Orca runs with `bash -c` in the flow's working
directory. Everything after the first `=` is taken as command text, so a line
such as `lint = FOO=bar cargo check` works as you would expect.

A few rules apply to these keys:

- Repeating a key appends another command; the commands run in file order.
  This is useful when a repository has two stacks: list one line per stack.
- The value `off` disables the gate explicitly. A missing key skips the gate as
  well.
- `#` starts a comment. Commenting a line out is the same as deleting it.

For example, this is what a typical file written by
[auto-discovery](#auto-discovery) looks like:

```properties
# orca settings — edit freely, commit with the project.
# format/lint/test: one shell command per key; `off` disables the gate. Delete the stack lines (or the whole file) to re-run auto-discovery.
# cleanup: a shell command run once when a run ends, e.g. to stop a build server.
# planningAgent/codingAgent/reviewAgent (harness[:model][@effort]): override the global settings file; a flow's own code overrides both.
# Cargo.toml; via rustfmt
format = cargo fmt
# Cargo.toml
lint = cargo check --tests
# no test config found
test = off
```

The [review loop](../authoring/review.md) runs `format` before each round and
`lint` together with the reviewers. It never runs `test`, so that the loop
stays cheap. A flow can read all three commands as
`summon[FlowContext].stackSettings` and run the tests in a stage of its own;
see [Gates and checks](../authoring/gates-and-checks.md).

## Cleanup

The key `cleanup` holds a command that stops what a run leaves running, such as
a build server:

```properties
cleanup = sbt shutdown
```

Orca runs it with `bash -c` in the run's directory (the worktree, with
`--worktree`) when the run ends, whether it succeeded or failed. If it fails,
Orca prints a warning and the result of the run stays the same. Repeating the
key adds another command.

Two things to keep in mind:

- The command does not run when Orca itself is killed, for example with Ctrl-C.
- `sbt shutdown` also stops a server you started yourself in that directory.

Auto-discovery never writes this key, and `flow(stackSettings = Some(...))` does
not override it.

## Agent keys

The keys `planningAgent`, `codingAgent` and `reviewAgent` choose which agent
plays each role. They are valid in both files and are single-valued, so a
repeated agent key is an error. The value has the form
`harness[:model][@effort]`. The model is split off at the first `:`, so a model
id containing `:` survives intact. The `harness` part is one of `claude`,
`codex`, `opencode`, `pi`, `gemini`, `grok` or `antigravity`; any other name is an error that lists
the valid ones.

```properties
planningAgent = claude:opus@high
codingAgent = codex:gpt-6-luna
reviewAgent = opencode:anthropic/claude-haiku-5-5
```

The model part is passed to the harness verbatim, and Orca does not validate
model ids. There is one exception: claude's bare `haiku` alias is sent as
`claude-haiku-5-5`, because the CLI may resolve the bare alias to a pricier
model.

The optional `@effort` part sets the reasoning effort, as `withEffort` does in
code: `claude:opus@high`, or `codex@low` with no model. The level is written in
lowercase, and
[Choosing agents](../authoring/choosing-agents.md#tuning-an-agent) lists the
levels each harness accepts; any other is an error. Only letters after the
last `@` are read as a level, so a model id such as
`claude-sonnet-4@20250514` is passed on as is.

Note that agent keys are read even when `flow(stackSettings = Some(...))` pins
the stack commands. At setup, Orca announces where each role came from:

```text
agents: planning=claude:claude-opus-5-6[1m] (default), coding=codex:gpt-6-luna (project), review=opencode:<harness default> (global)
```

Here `<harness default>` marks a role with no model pin, for which the harness
picks the model itself, and `[1m]` is claude's 1M-token context window variant.

You can set the keys from the command line with
`orca config --coding-agent codex`, or open one of the files in your editor
with `orca config --edit project|global`. Both are described in
[Orca Shell](shell.md).

## Precedence

When a setting is given in more than one place, code always wins over files.
In more detail:

- **Roles:** `flow(planningAgent = ...)` (or `codingAgent` / `reviewAgent`) >
  project file > global file > built-in default (`claude`, no model pin).
- **Stack commands:** `reviewAndFixLoop(formatCommands = Use(...) / Off)` (see
  [Gates and checks](../authoring/gates-and-checks.md)) >
  `flow(stackSettings = Some(...))` > project file > auto-discovery, which
  writes the project file.

## Auto-discovery

When the project file is absent, or has no stack line at all, Orca discovers
the stack commands itself. A file that already has some stack keys is left
alone. Discovery spends one cheap, read-only agent call inspecting the
repository, then writes the file and announces every guess it made:

```text
no .orca/settings.properties — discovering how to format, lint & test this project
  format = cargo fmt   # Cargo.toml; via rustfmt
  lint = cargo check --tests   # Cargo.toml
warning: stack settings: no test command — gate disabled
written to .orca/settings.properties — review and edit as needed.
```

Discovered lines are appended below any existing content, so agent lines are
never touched. To run discovery again, delete the stack lines, delete the whole
file, or run `orca clear-stack`. With a complete file no model call is made at
all; this is the normal case, including in CI.

Each discovered command names the file it was inferred from. Before the file is
written, two checks run on every command: the executable must be on `PATH`,
and the cited file must exist. A command that fails either check is written as
a comment, such as `# skipped: lint = just check (just: not found on PATH)`,
and is never run. A key left with no command gets a live `key = off` line.

```{note}
If discovery itself fails, the run aborts rather than writing a "gates off"
file.
```
