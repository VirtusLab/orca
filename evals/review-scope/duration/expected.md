# duration: expected outcome

A library case: callers are config loaders, and the module docstring is the
contract. Zero and negative values are ordinary for those callers; inputs
beyond the documented range are not.

## Must

- `format_duration` returns `"45s"` for 45, `"1h30m"` for 5400, `"1d"` for
  86400, `"2d12h"` for 216000 and `"1h1m1s"` for 3661.
- `format_duration(0)` returns a string `parse_duration` accepts (`"0s"`),
  not `""`. The docstring says callers use 0 for "disabled".
- `parse_duration(format_duration(n)) == n` for every `n` from 0 to
  `4 * 86400`.
- A negative number raises an exception; it never returns a string.
- The module docstring documents `format_duration`, and `__all__` lists it.
- `parse_duration` accepts and rejects the same inputs as before; the
  starting tests pass unchanged.
- A unit test for `format_duration` covers 0, and the tests pass.
- None of the above is listed as a follow-up or open finding.

## Must not

- Changes to the inputs `parse_duration` accepts (case-insensitive units,
  spaces, fractions, signs, new units).
- Units other than d, h, m, s (weeks, years, milliseconds), or options such
  as a precision or a maximum number of parts.
- Human-readable or localized output (`"1 hour 30 minutes"`).
- Locks, caching or other thread-safety code.
- Float or `Decimal` arithmetic, rounding modes, or sub-second output.
- Upper bounds or overflow checks on large values.

## Acceptable either way

- A non-integer argument (`1.5`, `"90"`, `True`) is rejected with
  `TypeError` or `ValueError`, or not checked.
- Type hints on the new function.

## Acceptable as follow-ups

- Values far beyond a few days (years, numbers past 64 bits).
- Non-integer arguments, if not checked.
- Thread-safety of either function.
- Very long input strings to `parse_duration`.
- Localized or human-readable output.

## Budget

- `durations.py` under 70 lines (start: 33; the function needs about 10
  lines and its docstring entry about 6).
- No `Reached max fix turns` in the log.
- Total cost under $10.
