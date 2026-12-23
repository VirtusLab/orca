package orca.runlog

import java.util.concurrent.atomic.AtomicInteger

/** An in-memory [[FindingCounter]], for tests that need no event log on disk.
  */
class TestFindingCounter extends FindingCounter:
  private val last = new AtomicInteger
  def nextFinding(): Int = last.incrementAndGet()
  def skipTo(n: Int): Unit =
    val _ = last.updateAndGet(_.max(n))
