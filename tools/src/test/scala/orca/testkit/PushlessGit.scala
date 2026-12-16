package orca.testkit

import orca.effect.Processes
import orca.WorkspaceWrite
import orca.tools.{NoDefaultBase, PushFailure, RuntimeGit}

/** The real git with the calls that need a remote stubbed — `push` and
  * `defaultBase` answer `pushAnswer` / `base`, `diffVsBase` the fixed
  * `branchDiff` — so a test driving the PR helpers needs no remote and its
  * summariser sees a small diff. Everything else is `underlying`, so branch and
  * commit work is real.
  *
  * `pushAnswer` and `base` are by-name: a test pins a refusal with a `Left`,
  * and the failures git throws rather than models (no permission, no network)
  * by throwing from the expression itself.
  */
class PushlessGit(
    underlying: RuntimeGit,
    branchDiff: String = "stub-diff",
    pushAnswer: => Either[PushFailure, Unit] = Right(()),
    base: => Either[NoDefaultBase, String] = Right("main")
) extends RuntimeGit:
  export underlying.{push => _, defaultBase => _, diffVsBase => _, *}

  def push()(using WorkspaceWrite, Processes): Either[PushFailure, Unit] =
    pushAnswer
  def defaultBase()(using Processes): Either[NoDefaultBase, String] = base
  def diffVsBase(base: String)(using Processes): String = branchDiff
