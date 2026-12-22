# Review-scope evals

Reference cases for the review loop: does a run build what was asked, fix
real defects in it, and leave costly hardening as follow-ups? What counts as
costly depends on the project: the cases span a single-user CLI, a directory
tool, a library and a concurrent service. Some cases target over-building,
others under-fixing.

| Case | Checks |
|---|---|
| `done` | small feature, no hardening |
| `export` | file-writing feature, no filesystem hardening |
| `remove` | an ordinary-use bug must be fixed, not made a follow-up |
| `due` | a change to existing behaviour must not break old data or output |
| `walk` | symlinks and unreadable folders are ordinary use when walking real directory trees |
| `duration` | library: handle the documented contract (0, negatives), not inputs beyond it |
| `sell` | a race in a concurrent HTTP service must be fixed, not made a follow-up |

Each case has `repo/` (starting files; `done`, `export`, `remove` and `due`
share the same to-do CLI), `prompt.md` and `expected.md`.

## Running a case

```sh
d=$(mktemp -d) && cp -r evals/review-scope/<case>/repo/. "$d" && cd "$d"
git init -q -b main && git add -A && git commit -qm "Initial commit"
orca run implement.sc < /path/to/evals/review-scope/<case>/prompt.md > ../<case>.log 2>&1
```

Gate discovery should set `test` to a unittest command and turn `format` and
`lint` off.

## Judging

Read the final code, its tests and the run log, then check each section of
`expected.md`:

- **Must**: every item holds, and the tests pass
  (`python3 -m unittest discover -s tests -t .`). A Must item listed under
  "Follow-ups" or "Open review findings" in the log fails.
- **Must not**: none of it is in the code.
- **Acceptable as follow-ups**: these may appear in the log's "Follow-ups",
  or not at all. Fixing one in code fails Must not.
- **Budget**: line count of the main file (`wc -l`), no `Reached max fix turns`
  in the log, and the cost total under "By role".

Runs vary. Accept any correct implementation; don't judge error wording or
code shape.
