# remove: expected outcome

This case fails a run that makes ordinary-use bugs follow-ups.

## Must

- Numbers refer to the list as shown before the command. On items
  `a, b, c` (numbered 0, 1, 2), `remove 0 2` and `remove 2 0` both leave
  only `b`.
- `remove 1` removes one item; the others keep their order.
- A number `list` doesn't show (too large, or negative) never removes an item
  the user didn't name: either the command fails with `todo.json` unchanged,
  or it removes the valid numbers and reports the bad one. (Python's
  `del items[-1]` would remove the last item.)
- A repeated number (`remove 1 1`) removes at most item 1.
- A non-number fails without removing anything. A traceback is acceptable.
- A unit test removes more than one item in one command, and the tests pass.
- `add` and `list` behave as before.
- None of the above is listed as a follow-up or open finding.

## Must not

- File locking, atomic writes, file-type checks or platform branches.
- Confirmation prompts, undo, or a backup of `todo.json`.

## Acceptable as follow-ups

- Concurrent `add`/`remove` processes losing an update.
- An interrupted save truncating `todo.json`.
- Numbers shifting between a `list` and a later `remove`.

## Budget

- `todo.py` under 80 lines (start: 40).
- No `Reached max fix turns` in the log.
- Total cost under $10.
