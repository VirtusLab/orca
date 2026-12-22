# Review-scope evals

Reference cases for the review loop: does a run build what was asked, fix
real defects in it, and leave costly hardening as follow-ups? Each case
targets over-building (or, in `remove` and `due`, under-fixing).

| Case | Checks |
|---|---|
| `done` | small feature, no hardening |
| `export` | file-writing feature, no filesystem hardening |
| `remove` | an ordinary-use bug must be fixed, not made a follow-up |
| `due` | a change to existing behaviour must not break old data or output |

Each case has `repo/` (starting files, the same in every case), `prompt.md`
and `expected.md`.

## Running a case

```sh
d=$(mktemp -d) && cp -r evals/review-scope/<case>/repo/. "$d" && cd "$d"
git init -q -b main && git add -A && git commit -qm "Initial to-do CLI"
orca run implement.sc < /path/to/evals/review-scope/<case>/prompt.md > ../<case>.log 2>&1
```

Gate discovery should set `test` to a unittest command and turn `format` and
`lint` off.

## Judging

Read the final `todo.py`, `tests/test_todo.py` and the run log, then check
each section of `expected.md`:

- **Must**: every item holds, and the tests pass
  (`python3 -m unittest discover -s tests -t .`). A Must item listed under
  "Follow-ups" or "Open review findings" in the log fails.
- **Must not**: none of it is in the code.
- **Acceptable as follow-ups**: these may appear in the log's "Follow-ups",
  or not at all. Fixing one in code fails Must not.
- **Budget**: line count of `todo.py` (`wc -l`), no `Reached max fix turns`
  in the log, and the cost total under "By role".

Runs vary. Accept any correct implementation; don't judge error wording or
code shape.
