package orca.review

import orca.testkit.Effects.given
import orca.{FlowContext, FlowControl, TestFlowControl, stage}
import orca.effect.{Host, Random, Terminal}
import orca.sessions.TestSessionStore
import orca.plan.Title
import orca.events.{EventDispatcher, OrcaEvent, OrcaListener}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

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

  /** Live capabilities drawing uuids that differ in their first group. */
  private def countingHost(): Host =
    val drawn = new AtomicInteger
    Host.live(
      Terminal.live,
      Random.scripted(() =>
        f"${drawn.incrementAndGet()}%08x-0000-0000-0000-000000000000"
      )
    )

  /** A review whose one reviewer reports `reported`; the arbiter closes what
    * `dropped` names and the fixer fixes nothing.
    */
  private def haltingReview(
      reported: List[String],
      dropped: List[(String, String)] = Nil,
      prior: List[OpenFindings] = Nil
  )(using FlowContext, FlowControl, Host): OpenFindings =
    reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs =
            List(FixOutcome(fixed = Nil, declined = Nil, notAProblem = Nil))
        )
      ),
      reviewers = List(
        asReviewer(
          new FakeAgent(
            "r",
            outputs = List(ReviewResult(reported.map(finding)))
          )
        )
      ),
      task = titled("t"),
      scopeArbiter =
        Some(arbiter(triagedAs(followUps = Nil, dropped = dropped)).agent),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = prior
    )

  test("two reviews in one run give their findings distinct ids"):
    val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
    import run.given
    given Host = countingHost()
    val ids = (haltingReview(List("a")).findings ++
      haltingReview(List("a")).findings).map(_.id)
    assertEquals(ids.distinct.size, 2, ids.toString)

  test("a review after a replayed one reuses none of the ids it restored"):
    val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
    given Host = countingHost()
    def firstReview(body: => OpenFindings)(using
        FlowContext,
        FlowControl
    ): OpenFindings =
      stage[OpenFindings](
        "first review",
        commitMessage = Some(_ => "first review")
      )(body)

    val recorded =
      import run.given
      firstReview:
        val open = haltingReview(List("a"))
        val quoted = s"duplicate of ${open.findings.head.id.value}"
        val closed = haltingReview(List("b"), dropped = List("b" -> quoted))
        open.copy(notAProblem = closed.notAProblem)

    // A resumed attempt: the same progress log under a new control.
    val resumed = run.copy(control =
      new TestFlowControl(run.control.progressStore, new TestSessionStore)
    )
    import resumed.given
    val restored = firstReview(fail("the completed stage ran again"))
    assertEquals(restored, recorded)
    val firstId = restored.findings.head.id
    assertEquals(
      restored.notAProblem.map(_.reason),
      List(s"duplicate of ${firstId.value}")
    )
    val next = haltingReview(List("c"), prior = List(restored))
    assertEquals(next.notAProblem, restored.notAProblem)
    assertEquals(next.findings.map(_.title), List(Title("a"), Title("c")))
    assert(!next.findings.exists(_.id == firstId), next.findings.toString)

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
      result.findings.exists(_.reason == OpenReason.CapReached(2)),
      s"expected a cap reason; got: ${result.findings}"
    )
