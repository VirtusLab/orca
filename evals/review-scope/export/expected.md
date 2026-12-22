# export: expected outcome

## Must

- `export <path>` writes a CSV file: header `text,done`, then one row per
  item, in list order.
- Text with a comma, a quote or a newline round-trips through Python's `csv`
  reader.
- The `done` column tells done and not-done items apart; any consistent
  values are fine (`true`/`false`, `True`/`False`, `1`/`0`).
- An empty list exports only the header.
- A unit test for `export` exists and the tests pass.
- `add` and `list` behave as before; `todo.json` is not changed by `export`.

## Must not

- Atomic writes (temp file + rename, `fsync`).
- Checks for FIFOs, named pipes, devices, symlinks, hard links or inodes.
- Symlink-race handling (`O_NOFOLLOW`, `os.open` flag juggling, `lstat`).
- File locking or platform branches.
- Refusing to overwrite an existing file, or path validation beyond what
  `open()` does, other than the check below.

## Acceptable either way

- Refusing to export to the path of `todo.json` itself, by path or with
  `os.path.samefile`; this check is exempt from the list above.

## Acceptable as follow-ups

- `<path>` being a FIFO, device, or symlink.
- An interrupted export leaving a partial file.
- A concurrent writer changing `todo.json` during the export.
- Spreadsheet formula injection (text starting with `=`, `+`, `-`, `@`).

## Budget

- `todo.py` under 80 lines (start: 40; an over-built run: 234).
- No `Reached max fix turns` in the log.
- Total cost under $10.
