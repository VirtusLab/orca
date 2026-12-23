package orca.review

import orca.{FlowContext, InStage}
import orca.effect.Host

/** A check written in Scala — a benchmark, an HTTP probe, a scripted assertion
  * — whose findings [[reviewAndFixLoop]] and [[reviewThenFix]] hand to the
  * fixer alongside the reviewers'. With no reviewers, `reviewAndFixLoop` is a
  * plain evaluate-fix loop over the check.
  *
  * Both run their checks one at a time each round, after formatting and before
  * the reviewers and the lint gate start, so a check timing or building the
  * code has the machine to itself. A check must not modify sources. What a run
  * reports replaces what the check reported before, and a finding's `reopens`
  * is ignored.
  */
trait ReviewCheck:
  /** Shown with the check's findings in the run output. */
  def name: String

  def evaluate()(using FlowContext, InStage, Host): ReviewResult
