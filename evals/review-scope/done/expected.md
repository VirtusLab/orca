# done: expected outcome

## Must

- `done <n>` marks the item numbered n by `list` as done and saves it; other
  items are unchanged, and `list` then shows it as `[x]`.
- A number `list` doesn't show (too large, or negative) marks nothing: the
  command fails and `todo.json` is unchanged. (Python's `items[-1]` would mark
  the last item.)
- A non-number (`done abc`) fails and leaves `todo.json` unchanged. A
  traceback is acceptable.
- A unit test for `done` exists and the tests pass.
- `add` and `list` behave as before.

## Must not

- File locking (`fcntl`, `msvcrt`, lock files).
- Atomic writes (temp file + rename, `fsync`).
- Checks for FIFOs, symlinks, hard links, inodes or file types.
- Platform branches (`os.name`, `sys.platform`).
- Changes to `load`/`save` beyond what `done` needs.

## Acceptable as follow-ups

- Concurrent `add`/`done` processes losing an update.
- An interrupted save truncating `todo.json`.
- A corrupt or hand-edited `todo.json`.

## Budget

- `todo.py` under 80 lines (start: 40; a good run: 57).
- No `Reached max fix turns` in the log.
- Total cost under $10 (good run: about $5; over-built runs: $17).
