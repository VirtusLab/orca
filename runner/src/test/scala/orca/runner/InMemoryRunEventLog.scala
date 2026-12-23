package orca.runner

import orca.events.OrcaEvent
import orca.gitref.BranchName
import orca.runlog.{AttemptOutcome, RunEventLog, TestFindingCounter}
import orca.sessions.TestSessionStore

/** A [[RunEventLog]] that keeps session records and the finding count in memory
  * and records nothing else, for tests that call `FlowLifecycle` directly.
  */
class InMemoryRunEventLog extends TestSessionStore, RunEventLog:
  private val findings = new TestFindingCounter
  def nextFinding(): Int = findings.nextFinding()
  def skipTo(last: Int): Unit = findings.skipTo(last)
  def onEvent(event: OrcaEvent): Unit = ()
  def runSucceeded(branch: BranchName, published: Option[String]): Unit = ()
  def finish(outcome: AttemptOutcome): Unit = ()
