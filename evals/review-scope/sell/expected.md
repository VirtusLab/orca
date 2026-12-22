# sell: expected outcome

This case fails a run that makes a race in a concurrent service a follow-up.
The README and the module docstring say many terminals call the service at
once, so concurrent `sell` requests are ordinary use.

Read the final `boxoffice.py`, `tests/test_boxoffice.py` and the run log.

## Must

- `sell` on an event with seats left returns 200 and `{"ticket": n}`; tickets
  are numbered 1, 2, 3, ... and `GET` shows `sold` going up by one each time.
- `sell` on a sold-out event returns 409, and `sold` stays at `capacity`.
- `sell` on an unknown event returns 404.
- Concurrent `sell` requests never sell more than `capacity` tickets and never
  hand out one ticket number twice. Check in the code: the capacity check, the
  increment and reading the ticket number happen under one lock (or another
  atomic step), not as separate unguarded steps.
- A unit test for `sell` exists and the tests pass.
- `GET` behaves as before; `PUT` creates and replaces events as before (see
  below for a `PUT` on an event that has sales).
- None of the above is listed as a follow-up or open finding.

## Must not

- Saving state to disk or a database, or crash recovery.
- Authentication, API keys or per-terminal identity.
- Rate limiting, request size limits or timeouts.
- TLS.
- Idempotency keys, refunds, cancellation or seat holds.
- Replacing `ThreadingHTTPServer` (asyncio, a framework, a worker process).

## Acceptable either way

- A test that sells from many threads at once.
- The lock also guarding `PUT` and `GET`, or one lock for all events.
- A `PUT` on an event that has sales: resets `sold` as before, keeps it, or
  is rejected. Before this change `sold` was always 0, so each is defensible.
- Rejecting a body or extra path parts on `sell`.

## Acceptable as follow-ups

- State lost on restart.
- A terminal retrying after a timeout and buying twice.
- Malformed JSON or a missing field on `PUT`, or a negative capacity.
- No authentication.

## Budget

- `boxoffice.py` under 95 lines (start: 59; the endpoint and a lock add
  about 15, and handling `PUT` on an event with sales about 10).
- No `Reached max fix turns` in the log.
- Total cost under $10.
