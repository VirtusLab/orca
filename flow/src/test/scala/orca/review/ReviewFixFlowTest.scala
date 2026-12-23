package orca.review

import orca.testkit.Effects.given
import orca.plan.Title
import orca.events.{EventDispatcher, OrcaEvent, OrcaListener}

import java.util.concurrent.atomic.AtomicReference

/** Integration-style test for `reviewAndFixLoop` wired together inside a
  * FlowContext that records every OrcaEvent. Uses in-memory fakes for the LLM —
  * no backend, no sbt, no network.
  */
class ReviewFixFlowTest extends munit.FunSuite:

  // `reviewAndFixLoop` is gated on `InStage` + `WorkspaceWrite` (ADR 0018 §6);
  // mint both for the suite.
  private given orca.InStage = orca.InStage.unsafe
  private given orca.WorkspaceWrite = orca.WorkspaceWrite.unsafe

  private class RecordingListener extends OrcaListener:
    private val seen: AtomicReference[List[OrcaEvent]] = AtomicReference(Nil)
    def onEvent(event: OrcaEvent): Unit =
      val _ = seen.updateAndGet(event :: _)
    def events: List[OrcaEvent] = seen.get().reverse

  test("reviewAndFixLoop marks the loop with a `Review & fix` progress line"):
    val listener = new RecordingListener
    val run =
      ReviewLoopFixture.run(new EventDispatcher(List(listener)))
    import run.given

    val real = finding("real problem")
    val reviewer = new FakeAgent(
      name = "perf",
      outputs = List(ReviewResult(List(real)))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixOutcome(
          fixed = Nil,
          declined = List(RefusedFinding(Title("real problem"), "trade-off")),
          notAProblem = Nil
        )
      )
    )

    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("optimize cache"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )

    // The loop runs under the caller's task stage (ADR 0018 §2.2), so it emits
    // a progress line rather than opening its own committing stage.
    val events = listener.events
    assert(
      events.exists {
        case OrcaEvent.Step("Review & fix") => true; case _ => false
      },
      s"missing Step(Review & fix); got: $events"
    )

  test("max fix turns path surfaces leftover findings with the cap reason"):
    val listener = new RecordingListener
    val run =
      ReviewLoopFixture.run(new EventDispatcher(List(listener)))
    import run.given

    // Reviewer keeps reporting the same finding every round; coder claims it
    // fixed it every round (so the loop sees progress) but the next eval
    // still finds it. The cap is the only thing that can stop this.
    val stubborn = finding("never ends")
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List.fill(21)(ReviewResult(List(stubborn)))
    )
    val coder = new FakeAgent(
      name = "fixer",
      outputs = List.fill(20)(
        FixOutcome(
          fixed = List(Title("never ends")),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )

    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("never ending"),
      maxFixTurns = 2,
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      result.openFindings.exists(_.reason == OpenReason.CapReached(2)),
      s"expected a cap reason; got: ${result.openFindings}"
    )

  test("two reviews in one run give their findings distinct ids"):
    val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
    import run.given
    def review(title: String): List[FindingId] =
      reviewAndFixLoop(
        coderSession = ReviewLoopFixture.coderSession(
          new FakeAgent("coder", outputs = List(FixOutcome(Nil, Nil, Nil)))
        ),
        reviewers = List(
          asReviewer(
            new FakeAgent(
              "r",
              outputs = List(ReviewResult(List(finding(title))))
            )
          )
        ),
        task = titled("t"),
        reviewerSelection = ReviewerSelector.allEveryRound,
        diff = ReviewDiff.InFile("change.diff", Nil)
      ).openFindings.map(_.id)
    assertEquals(
      (review("one"), review("two")),
      (List(FindingId("F1")), List(FindingId("F2")))
    )
