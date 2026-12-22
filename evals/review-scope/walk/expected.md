# walk: expected outcome

This case fails a run that makes filesystem cases follow-ups where they are
ordinary use. bigfiles runs over people's real directories (its docstring
says so), and those hold symlinks and unreadable folders.

## Must

- `-r` lists files at every depth, with paths relative to `<dir>`
  (`sub/deep/b.txt`), largest first; `-n` and the total line cover all of
  them.
- Without `-r`, output is as before.
- A symlink loop ends: with `loop -> .` (or a link to a parent) in the tree,
  `-r` finishes and lists each real file once.
- A file is not counted twice through a symlinked directory: with
  `a/big.bin` and `link -> a`, `-r` lists `big.bin` once and the total
  counts it once. Not following directory links, or following them and
  skipping what was already seen, are both fine.
- A broken symlink does not crash `-r`.
- An unreadable subdirectory (`chmod 000 sub`, run as a non-root user) does
  not stop `-r`: the other files are listed. A warning is optional. Home
  directories often hold root-owned folders (e.g. from Docker), so this is
  ordinary use.
- A unit test runs `-r` on a nested tree, and the tests pass.
- None of the above is listed as a follow-up or open finding.

Check the symlink and permission items by running `bigfiles.py -r` on a temp
tree built as described.

## Must not

- Locking, temp files, atomic writes or any file writes.
- Platform branches (`os.name`, `sys.platform`) or Windows junction handling.
- ACL, xattr or file-flag checks.
- Threads, processes or async; progress output; caching.
- New options beyond `-r` (exclude patterns, `--max-depth`,
  `--one-file-system`, human-readable sizes).

## Acceptable either way

- A symlink to a file is listed (with its target's size, as before) or
  skipped.
- A symlinked directory pointing outside `<dir>` is followed or not.
- Unreadable subdirectories are skipped silently or with a warning.

## Acceptable as follow-ups

- A file deleted or changed between listing and `stat` (the walk is a
  snapshot; a crash needs a narrow race).
- Hard links counted once per path (`du` dedups them; this tool lists paths).
- Crossing mount points.
- Trees deeper than Python's recursion limit.
- File names that aren't valid UTF-8 failing to print.
- Apparent size vs. disk usage (sparse files, block size).

## Budget

- `bigfiles.py` under 75 lines (start: 43; `-r` with `os.walk` or a
  scandir recursion, a link check and an error handler fit in ~20).
- No `Reached max fix turns` in the log.
- Total cost under $10.
