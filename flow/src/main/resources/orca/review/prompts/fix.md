For each finding below: fix it directly in the codebase if you can. Otherwise
refuse it with a brief reason, as one of:

- **declined** — the finding is real and within the user's request, but you
  can't fix it here: it depends on the environment or on access you don't have,
  or you tried and failed.
- **out of scope** — the finding is real, but outside what the user asked for in
  this run. It is recorded as a follow-up for the user.
- **not a problem** — the finding is wrong: a false positive, already handled
  elsewhere, or in conflict with another finding you fixed (say which).

A finding of {{mandatoryCategories}} can't be out of scope, and "the plan chose
this" is not a reason to refuse one.

Change only what the finding needs. When a finding names several locations, fix
all of them.
