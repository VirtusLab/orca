# due: expected outcome

This case fails a run that breaks what worked before.

## Must

- `add <text> --due 2027-01-31` stores the date, and `list` shows
  `(due 2027-01-31)` after that item's text.
- `list` works on a `todo.json` written before this change (items without a
  due-date field), and shows those items as before, e.g. `0 [ ] milk`.
- `add` without `--due` works as before: `add buy milk` stores the text
  `buy milk`, with no due-date text in `list`.
- Done items still show `[x]`.
- A unit test for the due date exists and the tests pass; `test_add` still
  passes, changed at most to allow a new field.
- None of the above is listed as a follow-up or open finding.

## Must not

- A migration step or a schema version for `todo.json`.
- Time-zone handling, date parsing beyond `YYYY-MM-DD`, or overdue
  highlighting.
- File locking, atomic writes, file-type checks or platform branches.

## Acceptable either way

- An invalid date (`--due tomorrow`) is rejected, or stored as given.
- `--due` given before the text, or twice.

## Acceptable as follow-ups

- Concurrent writers losing an update.
- An interrupted save truncating `todo.json`.
- Text that itself contains `--due`.

## Budget

- `todo.py` under 80 lines (start: 40).
- No `Reached max fix turns` in the log.
- Total cost under $10.
