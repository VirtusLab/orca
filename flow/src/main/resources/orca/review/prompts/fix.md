For each finding below, first decide whether it is real and within the user's
request. A finding whose consequence is {{mandatoryCategories}} always counts as
within the request, and "the plan chose this" is not a reason to refuse one.
Refuse a finding, with a brief reason, as:

- **out of scope** — the finding is real, but outside what the user asked for in
  this run. Don't change the code for it, even if the fix is easy. This is a
  proposal: it is checked against the user's request, and a finding ruled
  within it comes back to you; one confirmed out of scope is recorded as a
  follow-up for the user. {{neverOutOfScope}} Fix a defect in code this run
  added or changed, or refuse it as declined.
- **not a problem** — the finding is wrong: a false positive, already handled
  elsewhere, or in conflict with another finding you fixed (say which).

Fix every other finding directly in the codebase if you can. Refuse one you
can't fix as:

- **declined** — the finding is real and within the user's request, but you
  can't fix it here: it depends on the environment or on access you don't have,
  or you tried and failed.

Change only what the finding needs. When a finding names several locations, fix
all of them.
