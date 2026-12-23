package orca.runlog

/** Numbers the findings of one run, across its reviews and attempts: no two
  * calls return the same number, whichever attempt made them. Lives in the
  * event log rather than the committed progress log because a failed stage's
  * `git reset --hard` must not hand out again numbers that a resumed
  * conversation remembers. A lost event log starts the count over; [[skipTo]]
  * keeps it off the numbers still in use.
  *
  * Safe to call from any thread.
  */
private[orca] trait FindingCounter:
  /** The next number, from 1. */
  def nextFinding(): Int

  /** Never return a number up to `last` from here on. */
  def skipTo(last: Int): Unit

private[runlog] object FindingCounter:

  /** The last number taken since the last [[RunEvent.RunSucceeded]], 0 if none
    * was.
    */
  def last(events: List[RunEvent]): Int = events.foldLeft(0)(applied)

  /** `last` after `event`, by the rules of [[last]]. */
  def applied(last: Int, event: RunEvent): Int = event match
    case _: RunEvent.RunSucceeded     => 0
    case e: RunEvent.FindingsNumbered => e.upTo
    case _                            => last
