For each finding below, first decide whether it is real and within the user's
request. A finding of {{mandatoryCategories}} always counts as within the
request, and "the plan chose this" is not a reason to refuse one. Refuse a
finding, with a brief reason, as:

- **out of scope** — the finding is real, but outside what the user asked for in
  this run. Don't change the code for it, even if the fix is easy: it is
  recorded as a follow-up for the user. A defect in code this run added or
  changed is never out of scope, however much work it needs: fix it, or refuse
  it as declined. What this run decided, including docs or ADRs it wrote, is
  not what the user asked for: don't cite it as the scope. If a reviewer
  reports again a finding you judged out of scope, it disputes that call:
  change your verdict if its reason holds, otherwise keep it out of scope and
  answer the reason.
- **not a problem** — the finding is wrong: a false positive, already handled
  elsewhere, or in conflict with another finding you fixed (say which).

Fix every other finding directly in the codebase if you can. Refuse one you
can't fix as:

- **declined** — the finding is real and within the user's request, but you
  can't fix it here: it depends on the environment or on access you don't have,
  or you tried and failed.

Change only what the finding needs. When a finding names several locations, fix
all of them.
