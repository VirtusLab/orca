package orca.testkit

import orca.WorkspaceWrite
import orca.effect.{Clock, Processes}
import orca.tools.{
  BuildStatus,
  Comment,
  GitHubAvailability,
  GitHubTool,
  Issue,
  IssueHandle,
  PrCreateFailed,
  BuildWaitFailed,
  PrHandle,
  PrReadiness
}

import scala.concurrent.duration.FiniteDuration

/** A `GitHubTool` whose every endpoint throws. A suite reaching one or two of
  * them overrides those and inherits the refusals, so the trait's full surface
  * is listed once — and adding an endpoint costs one edit, not one per suite.
  */
class StubGitHubTool extends GitHubTool:
  protected def nyi(endpoint: String): Nothing =
    throw new NotImplementedError(s"$endpoint is not wired in this stub")

  def availability()(using Clock, Processes): GitHubAvailability = nyi(
    "availability"
  )
  def createPr(
      title: String,
      body: String,
      readiness: Option[PrReadiness]
  )(using
      WorkspaceWrite,
      Clock,
      Processes
  ): Either[PrCreateFailed, PrHandle] = nyi("createPr")
  def updatePr(pr: PrHandle, title: String, body: String)(using
      WorkspaceWrite,
      Processes
  ): Unit = nyi("updatePr")
  def readIssue(issue: IssueHandle)(using Clock, Processes): Issue = nyi(
    "readIssue"
  )
  def readIssueComments(
      issue: IssueHandle
  )(using Clock, Processes): List[Comment] =
    nyi("readIssueComments")
  def readPrComments(pr: PrHandle)(using Clock, Processes): List[Comment] =
    nyi("readPrComments")
  def writeComment(pr: PrHandle, body: String)(using
      WorkspaceWrite,
      Processes
  ): Unit =
    nyi("writeComment")
  def writeComment(issue: IssueHandle, body: String)(using
      WorkspaceWrite,
      Processes
  ): Unit = nyi("writeComment")
  def upsertComment(pr: PrHandle, marker: String, body: String)(using
      WorkspaceWrite,
      Clock,
      Processes
  ): Unit = nyi("upsertComment")
  def upsertComment(issue: IssueHandle, marker: String, body: String)(using
      WorkspaceWrite,
      Clock,
      Processes
  ): Unit = nyi("upsertComment")
  def buildStatus(pr: PrHandle)(using Clock, Processes): BuildStatus = nyi(
    "buildStatus"
  )
  def waitForBuild(
      pr: PrHandle,
      timeout: FiniteDuration,
      noChecksGrace: FiniteDuration
  )(using Clock, Processes): Either[BuildWaitFailed, BuildStatus] = nyi(
    "waitForBuild"
  )
