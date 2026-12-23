package orca.review

import orca.testkit.Effects.given
import orca.{Configured, StackSettings, StagePath, TestRun}
import orca.plan.{Task, Title}
import orca.agents.{BackendTag, SessionId, ToolSet, WireSessionId}
import orca.backend.{IdScheme, SessionSupport}
import orca.sessions.SessionRecord
import orca.events.{EventDispatcher, OrcaEvent, OrcaListener}
import orca.testkit.TempDirs
import orca.util.TextUtil

/** A coder for the fix-turn seeding tests: its durable session reads as live
  * when `existsResult`, so a test can exercise both the fresh (re-seed) and
  * live (no re-seed) branches of the fix turn. Always returns `fixOutcome`.
  */
private def seedProbingCoder(
    existsResult: Boolean,
    fixOutcome: FixReply
): FakeAgent =
  val support = SessionSupport.durable[BackendTag.ClaudeCode.type](
    IdScheme.ServerMinted,
    _ => existsResult
  )
  if existsResult then
    support.register(
      SessionId[BackendTag.ClaudeCode.type]("s"),
      WireSessionId[BackendTag.ClaudeCode.type]("wire-s")
    )
  new FakeAgent("coder", List(fixOutcome), sessions = support)

class ReviewAndFixTest extends munit.FunSuite:

  // `reviewAndFixLoop` is gated on `InStage` + `WorkspaceWrite` (ADR 0018 §6);
  // mint both for the suite.
  private given orca.InStage = orca.InStage.unsafe
  private given orca.WorkspaceWrite = orca.WorkspaceWrite.unsafe

  private def freshRun: TestRun =
    ReviewLoopFixture.run(new EventDispatcher(Nil))

  test("returns empty ReviewOutcome when no reviewer reports findings"):
    val run = freshRun
    import run.given
    val silentReviewer = new FakeAgent(
      name = "quiet",
      outputs = List(ReviewResult.empty)
    )
    val coder = new FakeAgent("coder")
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(silentReviewer)),
      task = titled("do the thing"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result, ReviewOutcome.empty)

  test("every finding a reviewer reports reaches the fixer"):
    // Nothing between the reviewer and the fix turn filters findings: all
    // three arrive in the one prompt the fixer is sent.
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "mixed",
      outputs = List(
        ReviewResult(
          List(finding("a"), finding("b"), finding("c"))
        )
      )
    )
    val coder = seedProbingCoder(
      existsResult = true,
      fixOutcome = FixReply(
        fixed = Nil,
        declined = Nil,
        notAProblem = Nil
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val fixPrompt =
      coder.seenPrompts.lastOption.getOrElse(fail("the fix turn never ran"))
    assert(fixPrompt.contains("F1 a"), fixPrompt)
    assert(fixPrompt.contains("F2 b"), fixPrompt)
    assert(fixPrompt.contains("F3 c"), fixPrompt)

  test("a finding is shown under the id the fixer is handed for it"):
    // The fixer narrates its work by id ("Fix F2"), so an id on screen that
    // named a different finding in the prompt would misattribute every fix.
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val first = new FakeAgent(
      name = "first",
      outputs = List(ReviewResult(List(finding("a"), finding("b"))))
    )
    val second = new FakeAgent(
      name = "second",
      outputs = List(ReviewResult(List(finding("c"))))
    )
    val coder =
      new FakeAgent(
        "coder",
        outputs = List(
          FixReply(
            fixed = Nil,
            declined = Nil,
            notAProblem = Nil
          )
        )
      )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(first), asReviewer(second)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    // Which reviewer finishes first decides the numbers.
    val shown = steps.messages
      .flatMap(_.linesIterator)
      .collectFirst { case s"- $id c" => id }
      .getOrElse(fail(steps.messages.mkString("\n")))
    assert(
      coder.seenPrompts.head.linesIterator.contains(s"$shown c"),
      coder.seenPrompts.mkString("\n")
    )

  test("a clean first round says there were no findings"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers =
        List(asReviewer(new FakeAgent("quiet", List(ReviewResult.empty)))),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      steps.messages.contains("No findings"),
      steps.messages.mkString("\n")
    )

  test("an exit with nothing left open prints no closing block"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers =
        List(asReviewer(new FakeAgent("quiet", List(ReviewResult.empty)))),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assert(
      !emitted.exists(_.startsWith("Findings still open")),
      emitted.mkString("\n")
    )

  test("the exit block names what the fixer rejected as not a problem"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(ReviewResult(List(finding("nit"))), ReviewResult.empty)
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = Nil,
          notAProblem = List("nit" -> "a false alarm")
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assert(
      emitted.contains(
        """Rejected as not a problem (1):
          |  - nit
          |    a false alarm""".stripMargin
      ),
      emitted.mkString("\n")
    )

  test("a clean exit still names what the fixer declined in an earlier round"):
    // The reviewer drops the finding once it is told the fixer refused it, so
    // the last round comes back clean while the refusal is still open. The
    // headline must not read as an all-clear.
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val nit = ReviewFinding(
      title = Title("nit"),
      description = "nit",
      location = Some(Location("src/main/Widget.scala", Some(12))),
      suggestion = None,
      reopens = None
    )
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("driver"), nit)),
        ReviewResult.empty
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("driver"),
          declined = List("nit" -> "deliberate"),
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assert(emitted.contains("No new findings"), emitted.mkString("\n"))
    // The location comes from round one, which is the only round that reported
    // the finding.
    assert(
      emitted.contains(
        """Findings still open (1):
          |  - nit
          |    at src/main/Widget.scala:12
          |    deliberate""".stripMargin
      ),
      emitted.mkString("\n")
    )

  test("the cap exit names what it leaves open, and why"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List.fill(2)(ReviewResult(List(finding("stubborn"))))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("stubborn"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      maxFixTurns = 1,
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assert(emitted.contains(capExitMessage(1)), emitted.mkString)
    assert(
      emitted.contains(
        s"""Findings still open (1):
           |  - stubborn
           |    ${OpenReason.CapReached(1).describe}""".stripMargin
      ),
      emitted.mkString("\n")
    )

  test("the halt exit names what the fixer refused, and its reason"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(
          List(finding("race in the driver"))
        )
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List(
            "race in the driver" -> "the lock covers it"
          ),
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assertEquals(
      emitted.count(
        _ == """Findings still open (1):
               |  - race in the driver
               |    the lock covers it""".stripMargin
      ),
      1,
      emitted.mkString("\n")
    )

  test("the cap exit keeps earlier declines alongside the capped findings"):
    val run = freshRun
    import run.given
    // Round one's decline and the finding still reported when the cap is hit
    // are both returned, each with its own reason.
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("driver"), finding("nit"))),
        ReviewResult(List(finding("stubborn")))
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("driver"),
          declined = List("nit" -> "deliberate"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      maxFixTurns = 1,
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F2"),
          Title("nit"),
          OpenReason.Declined("deliberate"),
          None,
          gate = None
        ),
        OpenFinding(
          FindingId("F3"),
          Title("stubborn"),
          OpenReason.CapReached(1),
          None,
          gate = None
        )
      )
    )

  test("a finding declined then fixed is neither reported nor re-sent"):
    val run = freshRun
    import run.given
    // The reviewer re-reports what round one declined and the fixer fixes it,
    // so the decline is stale: it must leave the result, and round three's
    // reviewers must not be told the finding is still declined.
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(
          List(
            finding("nit"),
            finding("driver")
          )
        ),
        ReviewResult(
          List(finding("nit").copy(reopens = Some(FindingId("F1"))))
        ),
        ReviewResult.empty
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("driver"),
          declined = List("nit" -> "deliberate"),
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("nit"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result, ReviewOutcome.empty)
    val roundThree = reviewer.seenPrompts
      .lift(2)
      .getOrElse(fail(s"expected three review rounds: ${reviewer.seenPrompts}"))
    assert(!roundThree.contains("deliberate"), roundThree)

  test("a declined finding re-reported under a new title and fixed is closed"):
    val run = freshRun
    import run.given
    // The re-report names the entry's id, so the fix closes it however the
    // reviewer worded it this time.
    val reworded =
      finding("nit, put differently").copy(reopens = Some(FindingId("F1")))
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("nit"), finding("driver"))),
        ReviewResult(List(reworded)),
        ReviewResult.empty
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("driver"),
          declined = List("nit" -> "deliberate"),
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("F1"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result, ReviewOutcome.empty)

  test("the default cap is 3 fix turns, so 4 review rounds"):
    val run = freshRun
    import run.given
    // The fixer always claims a fix, so only the cap stops the loop; the
    // reviewer is scripted for four rounds, and a fifth would throw.
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List.fill(4)(ReviewResult(List(finding("stubborn"))))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List.fill(3)(
        FixReply(
          fixed = List("stubborn"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(reviewer.seenPrompts.size, 4)

  test("the fix line says another review round follows the fixes"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("a"), finding("nit"), finding("cache"))),
        ReviewResult.empty
      )
    )
    // Refusals beside the fix: the fixes still decide the wording.
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = Nil,
          notAProblem = List("nit" -> "a false alarm")
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      scopeArbiter =
        Some(arbiter(triagedAsFollowUps("cache" -> "later")).agent),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      steps.messages.contains(
        "Fixed 1, declined 0, follow-ups 1, not a problem 1; " +
          "reviewing again after the fixes"
      ),
      steps.messages.mkString("\n")
    )

  test("the fix line promises no further review when nothing was fixed"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(ReviewResult(List(finding("a"))))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List("a" -> "no"),
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      steps.messages.contains(
        "Fixed 0, declined 1, follow-ups 0, not a problem 0"
      ),
      steps.messages.mkString("\n")
    )

  test("the loop numbers its rounds"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(ReviewResult(List(finding("a"))), ReviewResult.empty)
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      steps.messages.filter(_.startsWith("Round ")),
      List("Round 1", "Round 2")
    )

  test("the fix prompt carries each finding's description"):
    // Reviewers are asked for "a longer description with enough context for a
    // fixer to act"; the display rendering drops it, so the fix prompt has its
    // own.
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(
          List(
            ReviewFinding(
              title = Title("leaks a handle"),
              description = "DESCRIPTION-MARKER: the stream is never closed",
              location = None,
              suggestion = None,
              reopens = None
            )
          )
        )
      )
    )
    val coder = seedProbingCoder(
      existsResult = true,
      fixOutcome = FixReply(
        fixed = Nil,
        declined = Nil,
        notAProblem = Nil
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val fixPrompt =
      coder.seenPrompts.lastOption.getOrElse(fail("the fix turn never ran"))
    assert(fixPrompt.contains("DESCRIPTION-MARKER"), fixPrompt)

  test("a fixer reply naming an unknown id leaves the finding open"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(ReviewResult(List(finding("real bug"))))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List("F9" -> "not a bug"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("real bug"),
          OpenReason.Unaccounted,
          None,
          gate = None
        )
      )
    )
    val emitted = steps.messages
    assert(
      emitted.contains(
        "Fixer named F9, which it was not handed"
      ),
      emitted.mkString("\n")
    )

  test(
    "a finding declined in two rounds is recorded once, with the latest reason"
  ):
    val run = freshRun
    import run.given
    // The reviewer re-reports what the fixer declined, and the fixer declines
    // it again. That is one finding, so the result carries one entry.
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("nit"), finding("real bug"))),
        ReviewResult(
          List(
            finding("nit").copy(reopens = Some(FindingId("F1"))),
            finding("real bug")
          )
        )
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("real bug"),
          declined = List("nit" -> "deliberate"),
          notAProblem = Nil
        ),
        FixReply(
          fixed = Nil,
          declined = List("nit" -> "still deliberate"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("nit"),
          OpenReason.Declined("still deliberate"),
          None,
          gate = None
        ),
        OpenFinding(
          FindingId("F3"),
          Title("real bug"),
          OpenReason.Unaccounted,
          None,
          gate = None
        )
      )
    )

  test("a declined finding the last turn forgot is recorded once, not twice"):
    val run = freshRun
    import run.given
    // Round two's reply accounts for nothing, so "nit" is both an earlier
    // decline and now unaccounted for. Two entries would contradict each other
    // about the same finding; the exit records the latest reason only.
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(
          List(
            finding("nit"),
            finding("real bug")
          )
        ),
        ReviewResult(List(finding("nit").copy(reopens = Some(FindingId("F1")))))
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("real bug"),
          declined = List("nit" -> "deliberate"),
          notAProblem = Nil
        ),
        FixReply(
          fixed = Nil,
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("nit"),
          OpenReason.Unaccounted,
          None,
          gate = None
        )
      )
    )

  test("a reviewer joining in round three sees round one's declines"):
    val run = freshRun
    import run.given
    // A decline is the one thing a reviewer cannot recover by reading the code.
    // The set accumulates across rounds, so the late joiner's prompt — the
    // initial one, not a resume — carries what was settled before it started,
    // not merely what the previous round settled.
    val early = new FakeAgent(
      name = "early",
      outputs = List(
        ReviewResult(
          List(finding("a"), finding("b"))
        ),
        ReviewResult(List(finding("c"))),
        ReviewResult.empty
      )
    )
    val late = new FakeAgent("late", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = List("b" -> "by design"),
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("c"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val joinsInRoundThree = selector: (all, history) =>
      if history.size < 2 then all.filter(_.name.value == "early") else all
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(early), asReviewer(late)),
      task = titled("build the widget"),
      reviewerSelection = joinsInRoundThree,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val joined = late.seenPrompts.headOption
      .getOrElse(fail("the late reviewer never ran"))
    assert(joined.contains("- [F2] b: by design"), joined)

  test("runs multiple reviewers and merges their findings"):
    val run = freshRun
    import run.given
    val findingA = finding("A")
    val findingB = finding("B")
    val reviewerA = new FakeAgent(
      name = "a",
      outputs = List(ReviewResult(List(findingA)))
    )
    val reviewerB = new FakeAgent(
      name = "b",
      outputs = List(ReviewResult(List(findingB)))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List(
            "A" -> "ok-a",
            "B" -> "ok-b"
          ),
          Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewerA), asReviewer(reviewerB)),
      task = titled("multi"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings.map(_.title).toSet,
      Set(Title("A"), Title("B"))
    )

  test(
    "reviewer is called with the same session id on every round"
  ):
    // Cross-round session-threading contract: a reviewer's first call mints
    // its own chat, and every subsequent call resumes the SAME conversation.
    val run = freshRun
    import run.given
    val stubborn = finding("never ends")
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List.fill(4)(ReviewResult(List(stubborn)))
    )
    val coder = new FakeAgent(
      name = "fixer",
      outputs = List.fill(3)(
        FixReply(
          fixed = List("never ends"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("never ending"),
      maxFixTurns = 2,
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val reviewerSessions = reviewer.seenSessions
    assert(
      reviewerSessions.size >= 2,
      s"expected ≥ 2 reviewer calls, got $reviewerSessions"
    )
    assertEquals(
      reviewerSessions.distinct.size,
      1,
      s"reviewer must reuse one session across rounds; got ${reviewerSessions.map(SessionId.value)}"
    )

  test("a lint summariser that reports nothing is resumed on later rounds"):
    val run = freshRun
    import run.given
    // A reviewer, not the lint, keeps the loop iterating; the lint runs every
    // round and finds nothing, so its conversation holds no finding to repeat
    // and carries forward.
    val loud = new FakeAgent(
      name = "loud",
      outputs = List.fill(3)(ReviewResult(List(finding("never ends"))))
    )
    val summariser = new FakeAgent(
      name = "summariser",
      outputs = List.fill(3)(ReviewResult.empty)
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List.fill(2)(
        FixReply(
          fixed = List("never ends"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(loud)),
      task = titled("warm lint"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      // `echo` emits output so `lint` doesn't short-circuit before calling the
      // summariser.
      lint = Configured.Use(Lint(List("echo lint-output"), summariser.agent)),
      maxFixTurns = 2,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val lintSessions = summariser.seenSessions
    assertEquals(lintSessions.size, 3)
    assertEquals(
      lintSessions.distinct.size,
      1,
      s"a silent lint summariser must reuse one session; got ${lintSessions
          .map(SessionId.value)}"
    )

  test("a lint summariser that reports findings is not resumed"):
    val run = freshRun
    import run.given
    // The stale-findings guard: once the summariser has reported, its
    // conversation could repeat those findings on a later round whose commands
    // no longer show them, so the next round starts a fresh one.
    val quiet =
      new FakeAgent(name = "quiet", outputs = List.fill(2)(ReviewResult.empty))
    val summariser = new FakeAgent(
      name = "summariser",
      outputs = List.fill(2)(ReviewResult(List(finding("lint-found"))))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("lint-found"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(quiet)),
      task = titled("reporting lint"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Use(Lint(List("echo lint-output"), summariser.agent)),
      maxFixTurns = 1,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val lintSessions = summariser.seenSessions
    assertEquals(lintSessions.size, 2)
    assertEquals(
      lintSessions.distinct.size,
      2,
      s"a reporting lint summariser must not be resumed; got ${lintSessions
          .map(SessionId.value)}"
    )

  test("a diff in a file is pointed to in the reviewer's first prompt"):
    val run = freshRun
    import run.given
    val captureReviewer =
      new FakeAgent("capturing", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent("coder")
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(captureReviewer)),
      task = titled("do thing"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", List("Foo.scala"))
    )
    val sent = captureReviewer.seenPrompts.headOption
      .getOrElse(fail("the fresh-session run was never called"))
    assert(
      sent.contains("The complete diff is in `change.diff`"),
      s"diff path missing from prompt: $sent"
    )
    assert(sent.contains("do thing"), s"task missing from prompt: $sent")

  test("the reviewer's first prompt carries the task and the user's request"):
    // A reviewer given only the title argues with the fixer over choices the
    // planner settled in the description — which the fixer can see and it
    // cannot.
    val run =
      ReviewLoopFixture.run(
        new EventDispatcher(Nil),
        userPrompt = "add a median function"
      )
    import run.given
    val reviewer =
      new FakeAgent("capturing", outputs = List(ReviewResult.empty))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = Task(Title("Median"), "on an even count, average the two middle"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val sent = reviewer.seenPrompts.headOption
      .getOrElse(fail("the fresh-session run was never called"))
    assert(
      sent.contains("on an even count, average the two middle"),
      s"task description missing from prompt: $sent"
    )
    assert(
      sent.contains("add a median function"),
      s"user request missing from prompt: $sent"
    )

  test("the reviewer's first prompt carries a caller-supplied user request"):
    // The override exists for a flow whose prompt is only an issue reference.
    val run =
      ReviewLoopFixture.run(
        new EventDispatcher(Nil),
        userPrompt = "acme/widgets#42"
      )
    import run.given
    val reviewer =
      new FakeAgent("capturing", outputs = List(ReviewResult.empty))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("Median"),
      userRequest = Some("the median rounds down on ties"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val sent = reviewer.seenPrompts.headOption
      .getOrElse(fail("the fresh-session run was never called"))
    assert(
      sent.contains("the median rounds down on ties"),
      s"caller's user request missing from prompt: $sent"
    )
    assert(
      !sent.contains("acme/widgets#42"),
      s"the run prompt reached the reviewer instead: $sent"
    )

  test("the reviewer's first prompt names the stage's base commit"):
    // The base is sent alongside the diff, from the same `stageBaseCommit` the
    // diff is sampled against — not a second notion of "base".
    val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
    import run.given
    val base =
      run.context.git
        .headCommit()
        .getOrElse(fail("the fixture repo has no HEAD"))
    run.control.withStage("review", _ => Some(base)): _ =>
      val reviewer =
        new FakeAgent("capturing", outputs = List(ReviewResult.empty))
      val _ = reviewAndFixLoop(
        coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
        reviewers = List(asReviewer(reviewer)),
        task = titled("do thing"),
        reviewerSelection = ReviewerSelector.allEveryRound
      )
      val sent = reviewer.seenPrompts.headOption
        .getOrElse(fail("the fresh-session run was never called"))
      assert(sent.contains(s"since commit $base"), s"base missing: $sent")

  test("a diff in a file is framed without the stage's base commit or scope"):
    // The diff may describe a change set that isn't stage-base-to-tree,
    // so neither naming that commit as its base nor the sampled path's "since
    // its stage began" framing can be claimed: both send the reviewer to the
    // wrong history.
    val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
    import run.given
    val base =
      run.context.git
        .headCommit()
        .getOrElse(fail("the fixture repo has no HEAD"))
    run.control.withStage("review", _ => Some(base)): _ =>
      val reviewer =
        new FakeAgent("capturing", outputs = List(ReviewResult.empty))
      val _ = reviewAndFixLoop(
        coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
        reviewers = List(asReviewer(reviewer)),
        task = titled("do thing"),
        reviewerSelection = ReviewerSelector.allEveryRound,
        diff = ReviewDiff.InFile("change.diff", List("Foo.scala"))
      )
      val sent = reviewer.seenPrompts.headOption
        .getOrElse(fail("the fresh-session run was never called"))
      assert(!sent.contains("since commit"), s"base leaked into prompt: $sent")
      assert(
        !sent.contains("since its stage began"),
        s"stage-scoped framing leaked into prompt: $sent"
      )

  test("a sampled diff is framed as everything the stage has changed"):
    // The framing a diff in a file can't claim, on the path that can — a
    // reviewer that reads it as "since the last commit" would skip committed
    // work.
    val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
    import run.given
    val base =
      run.context.git
        .headCommit()
        .getOrElse(fail("the fixture repo has no HEAD"))
    run.control.withStage("review", _ => Some(base)): _ =>
      val reviewer =
        new FakeAgent("capturing", outputs = List(ReviewResult.empty))
      val _ = reviewAndFixLoop(
        coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
        reviewers = List(asReviewer(reviewer)),
        task = titled("do thing"),
        reviewerSelection = ReviewerSelector.allEveryRound
      )
      val sent = reviewer.seenPrompts.headOption
        .getOrElse(fail("the fresh-session run was never called"))
      assert(sent.contains("since its stage began"), s"framing missing: $sent")

  test("a whole-run diff reaches back past the enclosing stage"):
    // What an earlier stage committed is exactly what a stage-scoped diff
    // misses, and exactly what a final review over the branch has to see.
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val runStart =
      run.control.startingCommit.getOrElse(
        fail("the fixture recorded no run start")
      )
    os.write(run.context.workDir / "earlier.txt", "an earlier stage's work")
    assert(run.context.runtimeGit.commit("earlier stage").isRight)
    run.control.withStage("final review", _ => run.context.git.headCommit()):
      _ =>
        os.write(run.context.workDir / "later.txt", "this stage's work")
        val reviewer =
          new FakeAgent("capturing", outputs = List(ReviewResult.empty))
        val _ = reviewAndFixLoop(
          coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
          reviewers = List(asReviewer(reviewer)),
          task = titled("final review"),
          reviewerSelection = ReviewerSelector.allEveryRound,
          diff = ReviewDiff.WholeRun
        )
        val sent = reviewer.seenPrompts.headOption
          .getOrElse(fail("the fresh-session run was never called"))
        assert(
          sent.contains(s"since commit ${runStart.value}"),
          s"the run's starting commit must be the base: $sent"
        )
        assert(sent.contains("earlier.txt"), s"committed work missing: $sent")
        assert(sent.contains("later.txt"), s"uncommitted work missing: $sent")
        // The framing has to name the concrete base, not claim the run's full
        // history — after a corrupt-log restart the recorded base excludes the
        // first attempt's commits — and must not read as one stage's work.
        assert(
          sent.contains(s"everything changed since commit ${runStart.short}"),
          s"base-naming framing missing: $sent"
        )
        assert(
          !sent.contains("since its stage began"),
          s"stage framing leaked: $sent"
        )
        // The run's log also names the base, so a reader can tell what the final
        // review covered without opening a prompt.
        assert(
          steps.messages.contains(
            s"reviewing everything changed since commit ${runStart.short}"
          ),
          steps.messages.mkString("\n")
        )

  test("a whole-run diff is re-sampled, so a later round sees the fixes"):
    // The base is fixed for the run, the sample is not: a fix made after round
    // one has to show up in round two's change set.
    val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
    import run.given
    val reviewer = new FakeAgent(
      name = "capturing",
      outputs =
        List(ReviewResult(List(finding("needs fixing"))), ReviewResult.empty)
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("needs fixing"),
          declined = Nil,
          notAProblem = Nil
        )
      ),
      // The fix the second round must see; FakeAgent otherwise leaves the tree
      // untouched.
      onRun = () => os.write(run.context.workDir / "fixed.txt", "the fix")
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.WholeRun
    )
    val reReview = reviewer.seenPrompts.lift(1).getOrElse(fail("no re-review"))
    assert(reReview.contains("fixed.txt"), s"the fix is missing: $reReview")

  /** What a skipped whole-run review with no seeds returns. */
  private val skippedWholeRunReview =
    ReviewOutcome(
      Nil,
      skipped = Some(SkippedReview.NoStartingCommit),
      notAProblem = Nil
    )

  test("a whole-run review with no recorded starting commit is skipped"):
    // Without a base, diffing against anything else would review the wrong
    // range — so nothing runs, and the run is told why.
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.runWithoutStartingCommit(steps.dispatcher)
    import run.given
    // No scripted outputs: running either stub throws.
    val reviewer = new FakeAgent("never-runs")
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.WholeRun
    )
    assertEquals(result, skippedWholeRunReview)
    assert(reviewer.seenSessions.isEmpty, "no reviewer may run without a base")
    assert(
      steps.messages.exists(m =>
        m.contains("skipping this review") && m.contains("starting commit")
      ),
      steps.messages.mkString("\n")
    )

  test("a whole-run review whose base is not an ancestor of HEAD is skipped"):
    // The recorded commit no longer sits behind HEAD — a mid-run rebase, or a
    // fresh clone — so diffing against it would cover unrelated history. The
    // probe runs at review time: binding never checked a fresh run's commit.
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.runWithUnusableStartingCommit(steps.dispatcher)
    import run.given
    // No scripted outputs: running either stub throws.
    val reviewer = new FakeAgent("never-runs")
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.WholeRun
    )
    assertEquals(result, skippedWholeRunReview)
    assert(reviewer.seenSessions.isEmpty, "no reviewer may run without a base")
    assert(
      steps.messages.exists(_.contains("skipping this review")),
      steps.messages.mkString("\n")
    )

  test("a skipped whole-run review keeps what was seeded"):
    // The seeds are returned alongside the skip, not dropped: the PR body reads
    // this result, and nothing after the final loop reports what the per-task
    // runs left open.
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.runWithoutStartingCommit(steps.dispatcher)
    import run.given
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(new FakeAgent("never-runs"))),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.WholeRun,
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(declinedNit("F1", "the shape is deliberate"))
        )
      )
    )
    assertEquals(
      result,
      skippedWholeRunReview.copy(openFindings =
        List(declinedNit("F1", "the shape is deliberate"))
      )
    )

  test("a skipped whole-run review keeps the prior not-a-problem findings"):
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.runWithoutStartingCommit(steps.dispatcher)
    import run.given
    val prior = List(
      RejectedFinding(FindingId("F1"), Title("nit"), None, "a false alarm")
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(new FakeAgent("never-runs"))),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.WholeRun,
      priorReviews = List(ReviewOutcome.empty.copy(notAProblem = prior))
    )
    assertEquals(result, skippedWholeRunReview.copy(notAProblem = prior))

  test("seeds sharing an id stay separate findings"):
    // A run whose event log was lost numbers from `F1` again, so two tasks'
    // findings can share an id; the PR body must still carry both reasons.
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.runWithoutStartingCommit(steps.dispatcher)
    import run.given
    val inA = Some(Location("A.scala", None))
    val inB = Some(Location("B.scala", None))
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(new FakeAgent("never-runs"))),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.WholeRun,
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(
            declinedNit("F1", "task one declined it").copy(location = inA),
            declinedNit("F1", "task two declined it").copy(location = inB)
          )
        )
      )
    )
    assertEquals(
      result.openFindings,
      List(
        declinedNit("F1", "task one declined it").copy(location = inA),
        declinedNit("F2", "task two declined it").copy(location = inB)
      )
    )

  test("seeds of one defect are one finding, with the latest reason"):
    // Two tasks left the same title at the same place open: one defect, so
    // fixing it must clear one entry, not leave a twin behind.
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.runWithoutStartingCommit(steps.dispatcher)
    import run.given
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(new FakeAgent("never-runs"))),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.WholeRun,
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(
            declinedNit("F1", "task one declined it"),
            declinedNit("F3", "task two declined it too")
          )
        )
      )
    )
    assertEquals(
      result.openFindings,
      List(declinedNit("F1", "task two declined it too"))
    )

  private def seededLintFailure: OpenFinding =
    OpenFinding(
      FindingId("x"),
      Title("lint broke"),
      OpenReason.NotAProblemButFailing("a false alarm"),
      None,
      gate = Some(GateSource.Lint)
    )

  test("a seeded lint failure a clean lint run clears is gone after a decline"):
    val run = freshRun
    import run.given
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            FixReply(
              fixed = Nil,
              declined = List("a" -> "no access"),
              notAProblem = Nil
            )
          )
        )
      ),
      reviewers = List(
        asReviewer(
          new FakeAgent("r", outputs = List(ReviewResult(List(finding("a")))))
        )
      ),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Use(
        Lint(
          List("echo lint-output"),
          new FakeAgent("summariser", outputs = List(ReviewResult.empty)).agent
        )
      ),
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(
            seededLintFailure.copy(reason = OpenReason.Declined("not mine"))
          )
        )
      )
    )
    assertEquals(
      result.openFindings.map(_.reason),
      List(OpenReason.Declined("no access"))
    )

  test("a seeded check failure a clean check run clears is dropped"):
    val run = freshRun
    import run.given
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = Nil,
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      checks = List(new ScriptedCheck("bench", List(ReviewResult.empty))),
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(
            seededLintFailure.copy(gate = Some(GateSource.Check("bench")))
          )
        )
      )
    )
    assertEquals(result.openFindings, Nil)

  test("every prior review's open findings and rejections are carried"):
    val run = freshRun
    import run.given
    def prior(title: String): ReviewOutcome =
      ReviewOutcome.empty.copy(
        openFindings = List(
          OpenFinding(
            FindingId("x"),
            Title(title),
            OpenReason.Declined("no access"),
            None,
            gate = None
          )
        ),
        notAProblem = List(
          RejectedFinding(
            FindingId("F1"),
            Title(s"$title-alarm"),
            None,
            "a false alarm"
          )
        )
      )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(
        asReviewer(new FakeAgent("r", outputs = List(ReviewResult.empty)))
      ),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(prior("one"), prior("two"))
    )
    assertEquals(
      (
        result.openFindings.map(f => (f.id, f.title)),
        result.notAProblem.map(f => (f.id, f.title))
      ),
      (
        List(
          (FindingId("F2"), Title("one")),
          (FindingId("F3"), Title("two"))
        ),
        List(
          (FindingId("F1"), Title("one-alarm")),
          (FindingId("F4"), Title("two-alarm"))
        )
      )
    )

  test("a seeded lint failure a clean lint run doesn't report is dropped"):
    val result = seededLintLoop(
      seededLintFailure,
      lintReports = List(ReviewResult.empty),
      fixTurns = Nil
    )
    assertEquals(result.openFindings, Nil)

  /** A final loop with no reviewers, the lint gate reporting `lintReports` in
    * turn and the fixer replying `fixTurns`, seeded with `seed`.
    */
  private def seededLintLoop(
      seed: OpenFinding,
      lintReports: List[ReviewResult],
      fixTurns: List[FixReply]
  ): ReviewOutcome =
    val run = freshRun
    import run.given
    reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = fixTurns.map(t => t: Reply))
      ),
      reviewers = Nil,
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Use(
        Lint(
          List("echo lint-output"),
          new FakeAgent(
            "summariser",
            outputs = lintReports.map(r => r: Reply)
          ).agent
        )
      ),
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(ReviewOutcome.empty.copy(openFindings = List(seed)))
    )

  test("a seeded lint failure lint reports again gets a new id"):
    val result = seededLintLoop(
      seededLintFailure,
      lintReports = List(ReviewResult(List(finding("lint broke")))),
      fixTurns = List(
        FixReply(
          fixed = Nil,
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    assertEquals(result.openFindings.map(_.id), List(FindingId("F2")))

  test("a lint finding naming a reviewer's declined one leaves it open"):
    val declined = declinedNit("F1", "deliberate")
    val lintBroke =
      finding("lint broke").copy(reopens = Some(FindingId("F1")))
    val result = seededLintLoop(
      declined,
      lintReports = List(
        ReviewResult(List(lintBroke, finding("typo"))),
        ReviewResult.empty
      ),
      fixTurns = List(
        FixReply(
          fixed = List("typo"),
          declined = List("lint broke" -> "no access"),
          notAProblem = Nil
        )
      )
    )
    assertEquals(result.openFindings, List(declined))

  test("a seeded check failure stays when only lint runs"):
    val seed = seededLintFailure.copy(gate = Some(GateSource.Check("bench")))
    val result = seededLintLoop(
      seed,
      lintReports = List(ReviewResult.empty),
      fixTurns = Nil
    )
    assertEquals(result.openFindings, List(seed.copy(id = FindingId("F1"))))

  test("a seeded lint failure stays open when no lint gate runs"):
    val run = freshRun
    import run.given
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = Nil,
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews =
        List(ReviewOutcome.empty.copy(openFindings = List(seededLintFailure)))
    )
    assertEquals(
      result.openFindings,
      List(seededLintFailure.copy(id = FindingId("F1")))
    )

  test("a seeded gate finding a reviewer reports again becomes the reviewer's"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      "r",
      outputs = List(
        ReviewResult(
          List(finding("lint broke").copy(reopens = Some(FindingId("F1"))))
        ),
        ReviewResult.empty
      )
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = Nil,
          notAProblem = List("lint broke" -> "a false alarm")
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews =
        List(ReviewOutcome.empty.copy(openFindings = List(seededLintFailure)))
    )
    assertEquals(
      (result.openFindings, result.notAProblem.map(_.id)),
      (Nil, List(FindingId("F1")))
    )

  test("a gate that runs drops its seeded finding, not a reviewer's namesake"):
    val run = freshRun
    import run.given
    val reviewersFinding =
      seededLintFailure.copy(
        reason = OpenReason.Declined("no access"),
        gate = None
      )
    val gatesFinding =
      seededLintFailure.copy(gate = Some(GateSource.Check("bench")))
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(
        asReviewer(new FakeAgent("r", outputs = List(ReviewResult.empty)))
      ),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      checks = List(new ScriptedCheck("bench", List(ReviewResult.empty))),
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(reviewersFinding, gatesFinding)
        )
      )
    )
    assertEquals(
      result.openFindings,
      List(reviewersFinding.copy(id = FindingId("F1")))
    )

  test("a seeded follow-up a reviewer reports again never reaches the fixer"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      "r",
      outputs = List(
        ReviewResult(List(finding("nit").copy(reopens = Some(FindingId("F1")))))
      )
    )
    val followUp =
      OpenFinding(
        FindingId("x"),
        Title("nit"),
        OpenReason.OutOfScope("later"),
        None,
        gate = None
      )
    // No scripted fix reply: a fix turn would fail the loop.
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews =
        List(ReviewOutcome.empty.copy(openFindings = List(followUp)))
    )
    assertEquals(result.openFindings, List(followUp.copy(id = FindingId("F1"))))

  test("seeded open findings reach round one's reviewers and return at exit"):
    // `priorReviews` carries what the per-task runs left open into a final
    // loop: shown from round one — so reviewers don't re-report what was
    // already answered — and still in the exit record.
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent("r", outputs = List(ReviewResult.empty))
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(declinedNit("F1", "the shape is deliberate"))
        )
      )
    )
    val sent = reviewer.seenPrompts.headOption
      .getOrElse(fail("the reviewer was never called"))
    assert(
      sent.contains("- [F1] nit: the shape is deliberate"),
      s"seeded decline missing from the round-one prompt: $sent"
    )
    assertEquals(
      result,
      ReviewOutcome(
        List(declinedNit("F1", "the shape is deliberate")),
        skipped = None,
        notAProblem = Nil
      )
    )

  test("a flow's own open finding reaches round one's reviewers"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent("r", outputs = List(ReviewResult.empty))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(
            OpenFinding.custom(
              Title("p99 regressed"),
              "benchmark still 12% slower",
              None
            )
          )
        )
      )
    )
    val sent = reviewer.seenPrompts.headOption
      .getOrElse(fail("the reviewer was never called"))
    assert(
      sent.contains("- [F1] p99 regressed: benchmark still 12% slower"),
      s"custom open finding missing from the round-one prompt: $sent"
    )

  /** A finding titled "nit" under `id`, declined for `reason`. */
  private def declinedNit(id: String, reason: String): OpenFinding =
    OpenFinding(
      FindingId(id),
      Title("nit"),
      OpenReason.Declined(reason),
      None,
      gate = None
    )

  /** A loop over one reviewer reporting `reported` in round one and nothing
    * after, whose one fix turn answers `outcome`.
    */
  private def oneFixTurnLoop(
      reported: ReviewFinding,
      outcome: FixReply,
      prior: List[OpenFinding],
      scopeArbiter: orca.agents.Agent[?] = fixNowArbiter
  ): ReviewOutcome =
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      "r",
      outputs = List(ReviewResult(List(reported)), ReviewResult.empty)
    )
    reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(outcome))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      scopeArbiter = Some(scopeArbiter),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(ReviewOutcome.empty.copy(openFindings = prior))
    )

  private val nitRejected: List[(String, String)] =
    List("nit" -> "a false alarm")

  /** One round reporting `reported`, triaged by `scopeArbiter`, a fix turn
    * answering `fixReplies` in order, and a second round reporting
    * `reReported`.
    */
  private def triagedLoop(
      reported: List[ReviewFinding],
      fixReplies: List[FixReply],
      scopeArbiter: FakeAgent,
      run: TestRun = freshRun,
      reReported: List[ReviewFinding] = Nil
  ): (ReviewOutcome, FakeAgent) =
    import run.given
    val reviewer = new FakeAgent(
      "r",
      outputs = List(ReviewResult(reported), ReviewResult(reReported))
    )
    val coder = new FakeAgent("coder", outputs = fixReplies.map(r => r: Reply))
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      scopeArbiter = Some(scopeArbiter.agent),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    (result, coder)

  private val cacheFixed: FixReply =
    FixReply(
      fixed = List("cache"),
      declined = Nil,
      notAProblem = Nil
    )

  test("a finding the arbiter triages as a follow-up is one"):
    val (result, _) = triagedLoop(
      reported = List(finding("nit")),
      fixReplies = Nil,
      scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "not asked for"))
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("nit"),
          OpenReason.OutOfScope("not asked for"),
          None,
          gate = None
        )
      )
    )

  test("a follow-up never reaches the fixer"):
    val (_, coder) = triagedLoop(
      reported = List(finding("nit"), finding("cache")),
      fixReplies = List(cacheFixed),
      scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "not asked for"))
    )
    val fixPrompt = coder.seenPrompts.headOption.getOrElse("")
    assert(
      fixPrompt.contains("F2 cache") && !fixPrompt.contains("F1 nit"),
      fixPrompt
    )

  test(
    "a round whose every new finding is a follow-up or dropped ends the review"
  ):
    val steps = new ReviewLoopFixture.StepCapture
    val (_, coder) = triagedLoop(
      reported = List(finding("nit"), finding("nit again")),
      fixReplies = Nil,
      scopeArbiter = arbiter(
        triagedAs(
          followUps = List("nit" -> "later"),
          dropped = List("nit again" -> "duplicate of nit")
        )
      ),
      run = ReviewLoopFixture.run(steps.dispatcher)
    )
    assertEquals(
      (coder.seenPrompts, steps.messages.contains(AllTriagedMessage)),
      (Nil, true)
    )

  test("a dropped finding never reaches the fixer and is rejected, not open"):
    val (result, coder) = triagedLoop(
      reported = List(finding("nit"), finding("cache")),
      fixReplies = List(cacheFixed),
      scopeArbiter = arbiter(
        triagedAs(followUps = Nil, dropped = List("nit" -> "wrong"))
      )
    )
    val fixPrompt = coder.seenPrompts.headOption.getOrElse("")
    assertEquals(
      (fixPrompt.contains("F1 nit"), result),
      (
        false,
        ReviewOutcome(
          Nil,
          skipped = None,
          notAProblem = List(
            RejectedFinding(FindingId("F1"), Title("nit"), None, "wrong")
          )
        )
      )
    )

  test("a dropped finding reaches the next round's reviewers with its reason"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      "r",
      outputs = List(
        ReviewResult(List(finding("nit"), finding("cache"))),
        ReviewResult.empty
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(cacheFixed))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      scopeArbiter = Some(
        arbiter(
          triagedAs(followUps = Nil, dropped = List("nit" -> "wrong"))
        ).agent
      ),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val sent =
      TextUtil.collapseWhitespace(reviewer.seenPrompts.lift(1).getOrElse(""))
    assert(
      sent.contains(
        "These findings were closed, each with its reason: " +
          "- [F1] nit: wrong"
      ),
      sent
    )

  test("the scope arbiter is shown the recorded follow-ups by id"):
    val run = freshRun
    import run.given
    val scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "later"))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(
        asReviewer(
          new FakeAgent("r", outputs = List(ReviewResult(List(finding("nit")))))
        )
      ),
      task = titled("build the widget"),
      scopeArbiter = Some(scopeArbiter.agent),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(
        ReviewOutcome.empty.copy(openFindings =
          List(
            OpenFinding(
              FindingId("x"),
              Title("slash"),
              OpenReason.OutOfScope("not asked for"),
              None,
              gate = None
            )
          )
        )
      )
    )
    val sent = scopeArbiter.seenPrompts.headOption.getOrElse("")
    assert(
      sent.contains(
        "Follow-ups already in the backlog, by id, each with its reason:\n" +
          "- [F1] slash: not asked for"
      ),
      sent
    )

  test("the scope arbiter is shown what it closed in an earlier round"):
    val run = freshRun
    import run.given
    val scopeArbiter = arbiter(
      triagedAs(followUps = Nil, dropped = List("nit" -> "wrong")),
      triagedAs(followUps = Nil, dropped = List("nit" -> "still wrong"))
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(cacheFixed))
      ),
      reviewers = List(
        asReviewer(
          new FakeAgent(
            "r",
            outputs = List(
              ReviewResult(List(finding("nit"), finding("cache"))),
              ReviewResult(List(finding("nit")))
            )
          )
        )
      ),
      task = titled("build the widget"),
      scopeArbiter = Some(scopeArbiter.agent),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val sent = scopeArbiter.seenPrompts.lift(1).getOrElse("")
    assert(
      sent.contains(
        "Findings closed earlier, by id, each with its reason:\n- [F1] nit: wrong\n\n"
      ),
      sent
    )

  test("a disputed rejection is triaged again, and the new ruling replaces it"):
    val (result, _) = triagedLoop(
      reported = List(finding("nit"), finding("cache")),
      fixReplies = List(cacheFixed),
      scopeArbiter = arbiter(
        triagedAs(followUps = Nil, dropped = List("nit" -> "wrong")),
        triagedAs(followUps = Nil, dropped = List("nit" -> "still wrong"))
      ),
      reReported = List(finding("nit").copy(reopens = Some(FindingId("F1"))))
    )
    assertEquals(
      result.notAProblem,
      List(RejectedFinding(FindingId("F1"), Title("nit"), None, "still wrong"))
    )

  test("a re-report of an open finding is not triaged again"):
    val scopeArbiter = new FakeAgent("arbiter")
    val _ = oneFixTurnLoop(
      finding("nit").copy(reopens = Some(FindingId("F1"))),
      FixReply(
        fixed = Nil,
        declined = List("nit" -> "no access"),
        notAProblem = Nil
      ),
      prior = List(declinedNit("F1", "no access")),
      scopeArbiter = scopeArbiter.agent
    )
    assertEquals(scopeArbiter.seenPrompts, Nil)

  test("the scope arbiter runs read-only"):
    val scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "later"))
    val _ = triagedLoop(
      reported = List(finding("nit")),
      fixReplies = Nil,
      scopeArbiter = scopeArbiter
    )
    assertEquals(scopeArbiter.seenToolSets, List(ToolSet.ReadOnly))

  test(
    "with no scope arbiter given, the planning agent triages under its own cost role"
  ):
    val lead = arbiter(triagedAsFollowUps("nit" -> "later"))
    val run = ReviewLoopFixture.run(
      new EventDispatcher(Nil),
      lead = Some(lead.agent.withRole("planning"))
    )
    import run.given
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(
        asReviewer(
          new FakeAgent("r", outputs = List(ReviewResult(List(finding("nit")))))
        )
      ),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(lead.seenIdentities, List(("scope-arbiter", Some("planning"))))

  test("a not-a-problem verdict is returned as rejected, not open"):
    val result =
      oneFixTurnLoop(
        finding("nit"),
        FixReply(
          fixed = Nil,
          declined = Nil,
          notAProblem = nitRejected
        ),
        Nil
      )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        Nil,
        List(
          RejectedFinding(FindingId("F1"), Title("nit"), None, "a false alarm")
        )
      )
    )

  test("a seeded finding rejected as not a problem leaves the open set"):
    val result = oneFixTurnLoop(
      finding("nit").copy(reopens = Some(FindingId("F1"))),
      FixReply(
        fixed = Nil,
        declined = Nil,
        notAProblem = nitRejected
      ),
      prior = List(declinedNit("F1", "the shape is deliberate"))
    )
    assertEquals(result.openFindings, Nil)

  test("the fixer's declines reach the next round's reviewer, its fixes don't"):
    // A decline is the one thing a reviewer cannot recover by reading the tree:
    // nothing in the code says a finding was considered and refused. A "fixed"
    // title is the opposite — it answers the question the round exists to ask,
    // so it is deliberately withheld.
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("real bug"), finding("nit"))),
        ReviewResult.empty
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("real bug"),
          declined = List("nit" -> "the shape is deliberate"),
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val resumed = reviewer.seenPrompts
      .lift(1)
      .getOrElse(fail("the reviewer was never resumed"))
    assert(
      resumed.contains("- [F2] nit: the shape is deliberate"),
      s"decline missing from re-review prompt: $resumed"
    )
    assert(
      !resumed.contains("real bug"),
      s"fixed title leaked into re-review prompt: $resumed"
    )

  /** A fix turn fixing "real bug" and rejecting "nit" as not a problem. */
  private val fixedOneRejectedNit: FixReply =
    FixReply(
      fixed = List("real bug"),
      declined = Nil,
      notAProblem = nitRejected
    )

  test("a re-reported rejected finding reaches the fixer under its id"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("real bug"), finding("nit"))),
        ReviewResult(List(finding("nit").copy(reopens = Some(FindingId("F2")))))
      )
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        fixedOneRejectedNit,
        FixReply(
          fixed = Nil,
          declined = List("nit" -> "still disagree"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        List(
          OpenFinding(
            FindingId("F2"),
            Title("nit"),
            OpenReason.Declined("still disagree"),
            None,
            gate = None
          )
        ),
        Nil
      )
    )

  /** A fix turn that rejects "nit" as not a problem and does nothing else. */
  private val onlyNitRejected: FixReply =
    FixReply(
      fixed = Nil,
      declined = Nil,
      notAProblem = nitRejected
    )

  test("a reviewer's finding rejected as not a problem runs another round"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(ReviewResult(List(finding("nit"))), ReviewResult.empty)
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(onlyNitRejected))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val resumed = reviewer.seenPrompts
      .lift(1)
      .getOrElse(fail("the reviewer was never resumed"))
    assert(
      resumed.contains("- [F1] nit: a false alarm"),
      s"rejection missing from re-review prompt: $resumed"
    )

  test("a disputed rejection the fixer ignores is open"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("nit"), finding("bug"))),
        ReviewResult(
          List(
            finding("nit").copy(reopens = Some(FindingId("F1"))),
            finding("typo")
          )
        ),
        ReviewResult.empty
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            onlyNitRejected.copy(fixed = List("bug")),
            FixReply(
              fixed = List("typo"),
              declined = Nil,
              notAProblem = Nil
            )
          )
        )
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      (result.openFindings.map(f => (f.id, f.reason)), result.notAProblem),
      (List((FindingId("F1"), OpenReason.Unaccounted)), Nil)
    )

  test("a rejection gives way when the fixer fixes its re-report"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("nit"))),
        ReviewResult(
          List(finding("nit").copy(reopens = Some(FindingId("F1"))))
        ),
        ReviewResult.empty
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            onlyNitRejected,
            onlyNitRejected.copy(fixed = List("nit"), notAProblem = Nil)
          )
        )
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result.notAProblem, Nil)

  test(
    "a reviewer's re-report that doesn't name the rejection is a new finding"
  ):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List.fill(2)(ReviewResult(List(finding("nit"))))
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            onlyNitRejected,
            FixReply(
              fixed = Nil,
              declined = List("nit" -> "no access"),
              notAProblem = Nil
            )
          )
        )
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        List(
          OpenFinding(
            FindingId("F2"),
            Title("nit"),
            OpenReason.Declined("no access"),
            None,
            gate = None
          )
        ),
        List(
          RejectedFinding(
            FindingId("F1"),
            Title("nit"),
            None,
            "a false alarm"
          )
        )
      )
    )

  test("the fix line promises another round after a rejection-only turn"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(ReviewResult(List(finding("nit"))), ReviewResult.empty)
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(onlyNitRejected))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      steps.messages.contains(
        "Fixed 0, declined 0, follow-ups 0, not a problem 1; " +
          "reviewing again to show the reviewers what was rejected"
      ),
      steps.messages.mkString("\n")
    )

  test("a fix turn rejecting only a lint finding halts the loop"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    // One scripted summary: a second round's lint would fail the test.
    val summariser = new FakeAgent(
      name = "summariser",
      outputs = List(ReviewResult(List(finding("nit"))))
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(onlyNitRejected))
      ),
      reviewers = Nil,
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      // `echo` emits output so `lint` doesn't short-circuit before calling the
      // summariser.
      lint = Configured.Use(Lint(List("echo lint-output"), summariser.agent)),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assert(
      emitted.contains(
        "Fixed 0, declined 0, follow-ups 0, not a problem 1"
      ) && emitted.contains(FixerHaltMessage),
      emitted.mkString("\n")
    )

  test("a check's finding rejected on the halting turn stays open"):
    val run = freshRun
    import run.given
    val check =
      new ScriptedCheck("bench", List(ReviewResult(List(finding("nit")))))
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(onlyNitRejected))
      ),
      reviewers = Nil,
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      checks = List(check),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        List(
          OpenFinding(
            FindingId("F1"),
            Title("nit"),
            OpenReason.NotAProblemButFailing("a false alarm"),
            None,
            gate = Some(GateSource.Check("bench"))
          )
        ),
        Nil
      )
    )

  test("a check's finding rejected in two rounds is recorded once, open"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs =
        List(ReviewResult(List(finding("real bug"))), ReviewResult.empty)
    )
    val check = new ScriptedCheck(
      "bench",
      List.fill(2)(ReviewResult(List(finding("nit"))))
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            onlyNitRejected.copy(fixed = List("real bug")),
            onlyNitRejected
          )
        )
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      checks = List(check),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      (result.openFindings.map(_.reason), result.notAProblem),
      (
        List(
          OpenReason.NotAProblemButFailing("a false alarm")
        ),
        Nil
      )
    )

  /** A loop whose reviewer reports `real bug`, then nothing, beside a check
    * reporting one finding titled as each of `checkReports`, `None` for none.
    */
  private def checkedLoop(
      checkReports: List[Option[String]],
      fixReplies: List[FixReply]
  ): (ReviewOutcome, FakeAgent) =
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs =
        List(ReviewResult(List(finding("real bug"))), ReviewResult.empty)
    )
    val check = new ScriptedCheck(
      "bench",
      checkReports.map(r => ReviewResult(r.toList.map(finding)))
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = fixReplies.map(r => r: Reply))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      checks = List(check),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    (result, reviewer)

  test("a check's finding the fixer declined is gone once the check passes"):
    val (result, _) = checkedLoop(
      checkReports = List(Some("nit"), None),
      fixReplies = List(
        FixReply(
          fixed = List("real bug"),
          declined = List("nit" -> "no access"),
          notAProblem = Nil
        )
      )
    )
    assertEquals(result.openFindings, Nil)

  test("a check failure reworded each round is one open finding"):
    val (result, _) = checkedLoop(
      checkReports = List(Some("too slow"), Some("slower than the budget")),
      fixReplies = List(
        FixReply(
          fixed = List("real bug"),
          declined = List("too slow" -> "no access"),
          notAProblem = Nil
        ),
        FixReply(
          fixed = Nil,
          declined = List("slower than the budget" -> "no access"),
          notAProblem = Nil
        )
      )
    )
    assertEquals(
      result.openFindings.map(f => (f.title, f.reason)),
      List((Title("slower than the budget"), OpenReason.Declined("no access")))
    )

  test("reviewers aren't shown a finding of a gate that runs again"):
    val (_, reviewer) = checkedLoop(
      checkReports = List(Some("too slow"), None),
      fixReplies = List(
        FixReply(
          fixed = List("real bug"),
          declined = List("too slow" -> "no access"),
          notAProblem = Nil
        )
      )
    )
    val second = reviewer.seenPrompts
      .lift(1)
      .getOrElse(fail("the reviewer ran only once"))
    assert(!second.contains("too slow"), second)

  test("a gate's rejection beside a reviewer's decline halts the loop"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    // One scripted reply each: a second round would fail the test.
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(ReviewResult(List(finding("real bug"))))
    )
    val check =
      new ScriptedCheck("bench", List(ReviewResult(List(finding("nit")))))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            FixReply(
              fixed = Nil,
              declined = List("real bug" -> "no access"),
              notAProblem = nitRejected
            )
          )
        )
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      lint = Configured.Off,
      checks = List(check),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      steps.messages.contains(FixerHaltMessage),
      steps.messages.mkString("\n")
    )

  test("a finding the fixer skipped stays open when the loop goes on"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("nit"), finding("real bug"))),
        ReviewResult.empty
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(onlyNitRejected))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings.map(f => (f.title, f.reason)),
      List((Title("real bug"), OpenReason.Unaccounted))
    )

  test("a skipped finding reported again and fixed leaves the record"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("nit"), finding("real bug"))),
        ReviewResult(
          List(finding("real bug").copy(reopens = Some(FindingId("F2"))))
        ),
        ReviewResult.empty
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            onlyNitRejected,
            FixReply(
              fixed = List("real bug"),
              declined = Nil,
              notAProblem = Nil
            )
          )
        )
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result.openFindings, Nil)

  test(
    "a reviewer's re-report of a follow-up never reaches the fixer"
  ):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("real bug"), finding("nit"))),
        ReviewResult(
          List(
            finding("nit, now in scope")
              .copy(reopens = Some(FindingId("F2")))
          )
        )
      )
    )
    // One scripted fix reply: a second fix turn would fail the loop.
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixReply(
          fixed = List("real bug"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      scopeArbiter = Some(arbiter(triagedAsFollowUps("nit" -> "later")).agent),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F2"),
          Title("nit"),
          OpenReason.OutOfScope("later"),
          None,
          gate = None
        )
      )
    )

  test("the scope arbiter is handed the caller's user request"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      "r",
      outputs = List(ReviewResult(List(finding("nit"))))
    )
    val coder = new FakeAgent("coder")
    val scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "later"))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      userRequest = Some("make the widget blue"),
      scopeArbiter = Some(scopeArbiter.agent),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val sent = scopeArbiter.seenPrompts.headOption
      .getOrElse(fail("the scope arbiter was never called"))
    assert(
      sent.contains("The user's request for this run:\nmake the widget blue"),
      sent
    )

  test("without a run start the scope arbiter gets the loop's diff as partial"):
    val scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "later"))
    val _ = triagedLoop(
      reported = List(finding("nit")),
      fixReplies = Nil,
      scopeArbiter = scopeArbiter,
      run = ReviewLoopFixture.runWithoutStartingCommit(new EventDispatcher(Nil))
    )
    val sent = scopeArbiter.seenPrompts.headOption.getOrElse("")
    assert(
      sent.contains("The complete diff is in `change.diff`") &&
        sent.contains("This run may have changed code this diff does not show"),
      sent
    )

  test("the scope arbiter gets a caller-supplied diff, not the run's"):
    val scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "later"))
    val _ = triagedLoop(
      reported = List(finding("nit")),
      fixReplies = Nil,
      scopeArbiter = scopeArbiter
    )
    val sent = scopeArbiter.seenPrompts.headOption.getOrElse("")
    assert(
      sent.contains("The complete diff is in `change.diff`") &&
        !sent.contains("since commit"),
      sent
    )

  test("a re-reported follow-up is named as not sent to the fixer"):
    val steps = new ReviewLoopFixture.StepCapture
    val _ = triagedLoop(
      reported = List(finding("nit"), finding("cache")),
      fixReplies = List(cacheFixed),
      scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "not asked for")),
      run = ReviewLoopFixture.run(steps.dispatcher),
      reReported = List(finding("nit").copy(reopens = Some(FindingId("F1"))))
    )
    assert(
      steps.messages.contains(
        "Not sent to the fixer, already a follow-up: nit"
      ),
      steps.messages.mkString("\n")
    )

  test("the scope arbiter is handed the caller's scope instructions"):
    val scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "later"))
    val run = freshRun
    import run.given
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(
        asReviewer(
          new FakeAgent("r", outputs = List(ReviewResult(List(finding("nit")))))
        )
      ),
      task = titled("build the widget"),
      scopeArbiter = Some(scopeArbiter.agent),
      scopeInstructions = "CUSTOM-SCOPE-BRIEF",
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val sent = scopeArbiter.seenPrompts.headOption.getOrElse("")
    assert(sent.startsWith("CUSTOM-SCOPE-BRIEF"), sent)

  test("the scope arbiter's counts reach the run output"):
    val steps = new ReviewLoopFixture.StepCapture
    val _ = triagedLoop(
      reported = List(finding("nit")),
      fixReplies = Nil,
      scopeArbiter = arbiter(triagedAsFollowUps("nit" -> "later")),
      run = ReviewLoopFixture.run(steps.dispatcher)
    )
    assert(
      steps.messages.contains(
        "Scope arbiter: 0 to fix now, 1 follow-ups, 0 not a problem"
      ),
      steps.messages.mkString("\n")
    )

  test("a persistent disagreement ends at the cap, the re-report still open"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      name = "loud",
      outputs = List(
        ReviewResult(List(finding("nit"))),
        ReviewResult(
          List(finding("nit").copy(reopens = Some(FindingId("F1"))))
        ),
        ReviewResult(List(finding("nit").copy(reopens = Some(FindingId("F1")))))
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List.fill(2)(onlyNitRejected))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("build the widget"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      maxFixTurns = 2,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        List(
          OpenFinding(
            FindingId("F1"),
            Title("nit"),
            OpenReason.CapReached(2),
            None,
            gate = None
          )
        ),
        Nil
      )
    )

  test("a halt after a decline keeps the prior not-a-problem findings"):
    val run = freshRun
    import run.given
    val reviewer =
      new FakeAgent("r", outputs = List(ReviewResult(List(finding("nit")))))
    val prior = RejectedFinding(
      FindingId("F1"),
      Title("old nit"),
      None,
      "handled elsewhere"
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent(
          "coder",
          outputs = List(
            FixReply(
              fixed = Nil,
              declined = List("nit" -> "no access"),
              notAProblem = Nil
            )
          )
        )
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(ReviewOutcome.empty.copy(notAProblem = List(prior)))
    )
    assertEquals(result.notAProblem, List(prior))

  test("a new rejection keeps the prior not-a-problem findings"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent(
      "r",
      outputs = List(ReviewResult(List(finding("nit"))), ReviewResult.empty)
    )
    val prior = RejectedFinding(
      FindingId("F1"),
      Title("old nit"),
      None,
      "handled elsewhere"
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(
        new FakeAgent("coder", outputs = List(onlyNitRejected))
      ),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(ReviewOutcome.empty.copy(notAProblem = List(prior)))
    )
    assertEquals(
      result.notAProblem,
      List(
        prior,
        RejectedFinding(FindingId("F2"), Title("nit"), None, "a false alarm")
      )
    )

  test("prior not-a-problem findings reach round one and return at exit"):
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent("r", outputs = List(ReviewResult.empty))
    val prior = List(
      RejectedFinding(FindingId("F1"), Title("nit"), None, "a false alarm")
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("final review"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil),
      priorReviews = List(ReviewOutcome.empty.copy(notAProblem = prior))
    )
    val sent = reviewer.seenPrompts.headOption
      .getOrElse(fail("the reviewer was never called"))
    assert(
      sent.contains("- [F1] nit: a false alarm"),
      s"prior rejection missing from the round-one prompt: $sent"
    )
    assertEquals(result.notAProblem, prior)

  test(
    "an agentDriven reviewerSelection narrows the active set via its picker LLM"
  ):
    val run = freshRun
    import run.given
    val findingX = finding("only-x")
    val reviewerX = new FakeAgent(
      name = "x",
      outputs = List(ReviewResult(List(findingX)))
    )
    val reviewerY = new FakeAgent(
      name = "y"
      // promptOutputs intentionally empty: if the picker mistakenly chose y,
      // the loop would hit an empty iterator and throw.
    )
    val picker = new FakeAgent(
      name = "picker",
      outputs = List(SelectedReviewers(List("x")))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List("only-x" -> "accepted"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewerX), asReviewer(reviewerY)),
      reviewerSelection = ReviewerSelector.agentDriven(agent = picker.agent),
      task = titled("picker-routing check"),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("only-x"),
          OpenReason.Declined("accepted"),
          None,
          gate = None
        )
      )
    )

  test(
    "omitting reviewerSelection defaults to a picker on the lead's cheap tier"
  ):
    // With no reviewerSelection the default (`ReviewerSelector.default`)
    // resolves its picker as the review role's cheap tier (`ctx.reviewAgent.cheap`).
    // The control wires the coder as the lead, and FakeAgent.cheap == this, so
    // the default picker draws the reviewer pick from the coder's outputs
    // (then the fix) — proving selection routed through the context's lead.
    // "y" (empty outputs) would throw if the picker failed to narrow it out.
    val findingX = finding("only-x")
    val reviewerX = new FakeAgent(
      name = "x",
      outputs = List(ReviewResult(List(findingX)))
    )
    val reviewerY = new FakeAgent(name = "y")
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        SelectedReviewers(List("x")),
        FixReply(
          fixed = Nil,
          declined = List("only-x" -> "accepted"),
          notAProblem = Nil
        )
      )
    )
    val run =
      ReviewLoopFixture.run(
        new EventDispatcher(Nil),
        lead = Some(coder.agent)
      )
    import run.given
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewerX), asReviewer(reviewerY)),
      task = titled("default selection"),
      scopeArbiter = Some(fixNowArbiter),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("only-x"),
          OpenReason.Declined("accepted"),
          None,
          gate = None
        )
      )
    )
    assert(reviewerX.seenSessions.nonEmpty, "the picked reviewer must run")
    assert(
      reviewerY.seenSessions.isEmpty,
      "the default picker must narrow out the unpicked reviewer"
    )

  test("the default selection drops a reviewer that reported nothing"):
    // Three review rounds (two fix turns, then the cap). "quiet" reports
    // nothing in round one, so the default narrowing drops it: it must open
    // exactly one session. Its outputs cover all three rounds, so a regression
    // is reported by the assertion rather than by an exhausted iterator inside
    // the fan-out. "loud" keeps reporting, which keeps it — and the loop — in.
    val quiet =
      new FakeAgent(name = "quiet", outputs = List.fill(3)(ReviewResult.empty))
    val loud = new FakeAgent(
      name = "loud",
      outputs = List.fill(3)(ReviewResult(List(finding("stubborn"))))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        SelectedReviewers(List("quiet", "loud")),
        FixReply(
          fixed = List("stubborn"),
          declined = Nil,
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("stubborn"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val run =
      ReviewLoopFixture.run(
        new EventDispatcher(Nil),
        lead = Some(coder.agent)
      )
    import run.given
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(quiet), asReviewer(loud)),
      task = titled("narrowing check"),
      scopeArbiter = Some(fixNowArbiter),
      maxFixTurns = 2,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(quiet.seenSessions.size, 1)
    assertEquals(loud.seenSessions.size, 3)

  test("a lint-only round still leaves the next round with reviewers"):
    // Reviewer silence alone ends the loop, but a lint gate keeps it iterating
    // through it — and the fixer keeps editing. Narrowing must not strand those
    // rounds with zero reviewers, so the picked set comes back instead.
    val quiet =
      new FakeAgent(name = "quiet", outputs = List.fill(3)(ReviewResult.empty))
    val summariser = new FakeAgent(
      name = "summariser",
      outputs = List.fill(3)(ReviewResult(List(finding("lint-found"))))
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        SelectedReviewers(List("quiet")),
        FixReply(
          fixed = List("lint-found"),
          declined = Nil,
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("lint-found"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val run =
      ReviewLoopFixture.run(
        new EventDispatcher(Nil),
        lead = Some(coder.agent)
      )
    import run.given
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(quiet)),
      task = titled("lint keeps the loop going"),
      // `echo` emits output so `lint` doesn't short-circuit before calling the
      // summariser.
      lint = Configured.Use(Lint(List("echo lint-output"), summariser.agent)),
      maxFixTurns = 2,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(quiet.seenSessions.size, 3)

  test(
    "explicit allEveryRound reviewerSelection skips the LLM picker entirely"
  ):
    val run = freshRun
    import run.given
    val findingX = finding("only-x")
    val reviewerX = new FakeAgent(
      name = "x",
      outputs = List(ReviewResult(List(findingX)))
    )
    // The coder's promptOutputs is empty: if the loop wrongly invokes the
    // picker against `coder`, the empty iterator throws and the test fails.
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List("only-x" -> "accepted"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewerX)),
      task = titled("no-picker check"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("only-x"),
          OpenReason.Declined("accepted"),
          None,
          gate = None
        )
      )
    )

  test("the round's opening Step names every agent it runs"):
    // The lint gate is one of the named agents, not a silent extra.
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val summariser =
      new FakeAgent(name = "summariser", outputs = List(ReviewResult.empty))
    val _ = reviewAndFixLoop(
      coderSession =
        ReviewLoopFixture.coderSession(new FakeAgent(name = "coder")),
      reviewers = List(
        asReviewer(
          new FakeAgent(name = "a", outputs = List(ReviewResult.empty))
        ),
        asReviewer(
          new FakeAgent(name = "b", outputs = List(ReviewResult.empty))
        )
      ),
      task = titled("named agents"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      // `echo` emits output so `lint` doesn't short-circuit before calling the
      // summariser.
      lint = Configured.Use(Lint(List("echo lint-output"), summariser.agent)),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      steps.messages.contains("Running 3 review agents: a, b, lint"),
      steps.messages.mkString("\n")
    )

  test("each agent's Step lands on listeners as it finishes, not at end"):
    // Two reviewers gated on latches we control: gate2 releases first, so
    // the second reviewer must finish first; its Step must be visible to a
    // listener BEFORE the slower first reviewer's Step. A serialised
    // (collect-then-emit) implementation would emit them in configured
    // order regardless of completion — this test would fail.
    val gate1 = new java.util.concurrent.CountDownLatch(1)
    val gate2 = new java.util.concurrent.CountDownLatch(1)
    val firstStepAt =
      new java.util.concurrent.atomic.AtomicReference[String]("")
    val secondStepFinishedLatch = new java.util.concurrent.CountDownLatch(1)
    val listener: OrcaListener = (e: OrcaEvent) =>
      e match
        case OrcaEvent.Step(msg) if msg.contains("slow:") =>
          val _ = firstStepAt.compareAndSet("", "slow")
        case OrcaEvent.Step(msg) if msg.contains("fast:") =>
          val _ = firstStepAt.compareAndSet("", "fast")
          secondStepFinishedLatch.countDown()
        case _ => ()
    val run =
      ReviewLoopFixture.run(new EventDispatcher(List(listener)))
    import run.given

    def gatedReviewer(
        label: String,
        gate: java.util.concurrent.CountDownLatch
    ): FakeAgent =
      new FakeAgent(
        name = label,
        outputs = List(ReviewResult.empty),
        onRun = () =>
          val ok = gate.await(2, java.util.concurrent.TimeUnit.SECONDS)
          assert(ok, s"$label gate never opened")
      )

    val slow = gatedReviewer("slow", gate1)
    val fast = gatedReviewer("fast", gate2)
    val runner = new Thread(() =>
      // The suite's token belongs to the thread that built the suite; this
      // runner thread needs its own.
      given orca.WorkspaceWrite = orca.WorkspaceWrite.unsafe
      val _ = reviewAndFixLoop(
        coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
        reviewers = List(asReviewer(slow), asReviewer(fast)),
        task = titled("ordering check"),
        reviewerSelection = ReviewerSelector.allEveryRound,
        diff = ReviewDiff.InFile("change.diff", Nil)
      )
    )
    runner.start()
    // Release the second reviewer first, wait for its Step, then release the
    // first one — proves the fast finisher emits without being held back.
    gate2.countDown()
    val gotFast = secondStepFinishedLatch.await(
      2,
      java.util.concurrent.TimeUnit.SECONDS
    )
    assert(gotFast, "the fast reviewer's Step never reached the listener")
    assertEquals(
      firstStepAt.get(),
      "fast",
      "expected the fast reviewer's Step to land first, not the slow one's"
    )
    gate1.countDown()
    runner.join(5000)

  test("lint runs concurrently with reviewers (deterministic via latch)"):
    val run = freshRun
    import run.given
    // Two-party rendezvous: each branch counts down on entry and awaits the
    // other. If the loop runs them sequentially the second branch never
    // starts (first is blocked on await) — the awaits time out and the test
    // fails. Concurrent execution releases both and proceeds.
    val rendezvous = new java.util.concurrent.CountDownLatch(2)
    val timeoutMs = 2000L

    def rendezvousReviewer(label: String): FakeAgent =
      new FakeAgent(
        name = label,
        outputs = List(ReviewResult.empty),
        onRun = () =>
          rendezvous.countDown()
          val ok = rendezvous.await(
            timeoutMs,
            java.util.concurrent.TimeUnit.MILLISECONDS
          )
          if !ok then
            fail(
              s"$label timed out waiting for the other branch — " +
                "they ran sequentially"
            )
      )

    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(rendezvousReviewer("reviewer"))),
      task = titled("concurrency check"),
      // echo emits output so `lint` doesn't short-circuit on empty stdout
      // and actually calls the (rendezvousing) LLM summariser.
      lint = Configured.Use(
        Lint(List("echo lint-output"), rendezvousReviewer("lint").agent)
      ),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )

  test("a round fan-out is capped, and the lint gate still starts with it"):
    val run = freshRun
    import run.given
    // The roster is user-extensible (ADR 0023), so the width must not follow
    // it. A rendezvous the size of the cap pins both bounds without a timing
    // margin: no turn returns until that many have entered, so the width
    // cannot be narrower, and `mapParUnordered` holds it to no wider. It also
    // fixes the first batch's entry indices at `0 until` the cap — a later
    // task cannot be drawn while every slot is parked — so the gate's index
    // proves it was queued ahead of the reviewers rather than behind them.
    val batch =
      new java.util.concurrent.CountDownLatch(MaxConcurrentReviewTasks)
    val live = new java.util.concurrent.atomic.AtomicInteger(0)
    val peak = new java.util.concurrent.atomic.AtomicInteger(0)
    val entered = new java.util.concurrent.atomic.AtomicInteger(0)
    val lintEntry = new java.util.concurrent.atomic.AtomicInteger(-1)

    def turn(label: String, onEntry: Int => Unit = _ => ()): FakeAgent =
      new FakeAgent(
        name = label,
        outputs = List(ReviewResult.empty),
        onRun = () =>
          onEntry(entered.getAndIncrement())
          val now = live.incrementAndGet()
          val _ = peak.updateAndGet(_.max(now))
          batch.countDown()
          val together = batch.await(5, java.util.concurrent.TimeUnit.SECONDS)
          val _ = live.decrementAndGet()
          if !together then
            fail(
              s"$label timed out — fewer than $MaxConcurrentReviewTasks " +
                "turns ran at once"
            )
      )

    val oversized =
      (0 to MaxConcurrentReviewTasks).toList.map(i => asReviewer(turn(s"r$i")))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = oversized,
      task = titled("fan-out check"),
      lint = Configured.Use(
        Lint(List("echo lint-output"), turn("lint", lintEntry.set).agent)
      ),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(oversized.size, MaxConcurrentReviewTasks + 1)
    assertEquals(peak.get(), MaxConcurrentReviewTasks)
    assert(
      lintEntry.get() >= 0 && lintEntry.get() < MaxConcurrentReviewTasks,
      s"the lint gate started at ${lintEntry.get()}, not in the first batch"
    )

  test("formatCommands run before the first round and after each fix turn"):
    val run = freshRun
    import run.given
    // The formatter appends one line per run. One fix turn, so it runs twice.
    val counter = TempDirs.dir() / "fmt-count"
    val reviewer = new FakeAgent(
      name = "r",
      outputs =
        List(ReviewResult(List(finding("needs fixing"))), ReviewResult.empty)
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("needs fixing"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("format check"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      formatCommands = Configured.Use(List(s"echo x >> '$counter'")),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val runs = if os.exists(counter) then os.read.lines(counter).size else 0
    assertEquals(runs, 2)

  test("a failing format command doesn't stop the ones after it"):
    val run = freshRun
    import run.given
    // `false` exits nonzero; the loop is fail-open on format commands, so the
    // second command must still run.
    val log = TempDirs.dir() / "fmt-log"
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent("coder")
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("fail-open format"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      formatCommands = Configured.Use(List("false", s"echo ran >> '$log'")),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(os.read.lines(log).toList, List("ran"))

  test("a failing format command is named in a Step, with its exit code"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("reported format failure"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      formatCommands = Configured.Use(List("exit 3")),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assert(
      emitted.contains("format command failed (exit 3): exit 3"),
      emitted.mkString("\n")
    )

  test("a format command that succeeds says nothing"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
      reviewers = List(asReviewer(reviewer)),
      task = titled("silent format success"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      formatCommands = Configured.Use(List("true")),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    val emitted = steps.messages
    assert(
      !emitted.exists(_.startsWith("format command failed")),
      emitted.mkString("\n")
    )

  test(
    "FromSettings + non-empty settings: format commands run in order, lint " +
      "gate built on the lead's cheap tier"
  ):
    // Both parameters omitted (FromSettings). The format commands come from
    // `stackSettings.format` and must run sequentially; the lint gate must be
    // `Lint(stackSettings.lint, ctx.reviewAgent.cheap)` — the review-role FakeAgent's
    // `cheap` is itself, so the lint summary drains the LEAD's scripted
    // output, proving the summariser wiring.
    val fmtLog = TempDirs.dir() / "fmt-log"
    val lead = new FakeAgent(
      name = "lead",
      outputs = List(ReviewResult(List(finding("lint-found"))))
    )
    val run = ReviewLoopFixture.run(
      new EventDispatcher(Nil),
      lead = Some(lead.agent),
      stackSettings = StackSettings(
        format = List(s"echo first >> '$fmtLog'", s"echo second >> '$fmtLog'"),
        lint = List("echo lint-output")
      )
    )
    import run.given
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List("lint-found" -> "accepted"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("settings-driven gates"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    // Before the first round and after the one fix turn.
    assertEquals(
      os.read.lines(fmtLog).toList,
      List("first", "second", "first", "second")
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("lint-found"),
          OpenReason.Declined("accepted"),
          None,
          gate = Some(GateSource.Lint)
        )
      )
    )

  test("FromSettings + empty settings: no format, no lint (≡ omission)"):
    // Empty settings ≡ no gate: no `Lint` is built, and the loop behaves
    // exactly like omitting the gate.
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent("coder")
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("empty settings"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result, ReviewOutcome.empty)

  test("Configured.Off keeps both gates off despite non-empty settings"):
    // Settings define format + lint, but the call opts out. The format
    // command would create `fmtLog` if it ran.
    val fmtLog = TempDirs.dir() / "fmt-log"
    val run = ReviewLoopFixture.run(
      new EventDispatcher(Nil),
      stackSettings = StackSettings(
        format = List(s"echo x >> '$fmtLog'"),
        lint = List("echo lint-output")
      )
    )
    import run.given
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent("coder")
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("explicitly off"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      formatCommands = Configured.Off,
      lint = Configured.Off,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result, ReviewOutcome.empty)
    assert(!os.exists(fmtLog), "format must not run under Configured.Off")

  test("Configured.Use beats non-empty settings"):
    // Settings define their own format + lint, but explicit `Use` values win:
    // only the explicit format command runs, and the explicit summariser (not
    // the lead that FromSettings would resolve) handles lint.
    val fmtLog = TempDirs.dir() / "fmt-log"
    val run = ReviewLoopFixture.run(
      new EventDispatcher(Nil),
      stackSettings = StackSettings(
        format = List(s"echo settings >> '$fmtLog'"),
        lint = List("echo from-settings")
      )
    )
    import run.given
    val summariser =
      new FakeAgent("summariser", outputs = List(ReviewResult.empty))
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent("coder")
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("explicit override"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      formatCommands = Configured.Use(List(s"echo explicit >> '$fmtLog'")),
      lint = Configured.Use(Lint(List("echo overridden"), summariser.agent)),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(result, ReviewOutcome.empty)
    assertEquals(os.read.lines(fmtLog).toList, List("explicit"))

  test("reviewer LLM runs are tagged with the cost role"):
    // The loop keeps reviewer identity as the bare slug and tags the LLM run
    // with the `reviewer` role (not a renamed copy) so `CostTracker` can
    // group/subtotal the spend without a stringly identity convention.
    val run = freshRun
    import run.given
    val reviewer = new FakeAgent("performance", List(ReviewResult.empty))
    val coder = new FakeAgent("coder")
    val _ = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("cost labelling"),
      reviewerSelection = ReviewerSelector.allEveryRound,
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      reviewer.seenIdentities,
      List(("performance", Some("reviewer")))
    )

  test("a selector runs exactly the roster entries it returns"):
    // Roster-bound contract: `prepare` is handed the roster as opaque
    // `RosterEntry` handles and can only return a subset/permutation of them —
    // a foreign agent is unrepresentable. Here the selector keeps only "x", so
    // "y" (an empty-output stub that would throw if run) must never run.
    val run = freshRun
    import run.given
    val rosterX = new FakeAgent(
      name = "x",
      outputs = List(ReviewResult(List(finding("from-x"))))
    )
    val rosterY = new FakeAgent(name = "y") // no outputs: throws if run
    val onlyX = selector((all, _) => all.filter(_.name.value == "x"))
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List("from-x" -> "ok"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(rosterX), asReviewer(rosterY)),
      reviewerSelection = onlyX,
      task = titled("roster-bound selection"),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("from-x"),
          OpenReason.Declined("ok"),
          None,
          gate = None
        )
      )
    )
    assert(rosterX.seenSessions.nonEmpty, "the selected reviewer must run")
    assert(
      rosterY.seenSessions.isEmpty,
      "an unselected reviewer must not run"
    )

  test("an empty selection runs no reviewers and stops the round honestly"):
    // An empty selection means exactly what it says: no reviewers run this
    // round. With nothing found, the run ends — the loop never resurrects the
    // roster behind the selector's back, and the (empty-output) coder is never
    // asked to fix anything. The round says so,
    // since converging on nothing is otherwise indistinguishable from a clean
    // review.
    val steps = new ReviewLoopFixture.StepCapture
    val run = ReviewLoopFixture.run(steps.dispatcher)
    import run.given
    val rosterA = new FakeAgent(name = "a") // no outputs: throws if run
    val emptySelector = selector((_, _) => Nil)
    val coder = new FakeAgent(name = "coder") // throws if a fix turn runs
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(rosterA)),
      reviewerSelection = emptySelector,
      task = titled("empty selection"),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assert(
      rosterA.seenSessions.isEmpty,
      "an unselected reviewer must not run"
    )
    assertEquals(
      result,
      ReviewOutcome.empty,
      "empty selection ⇒ no findings ⇒ loop stops with nothing accumulated"
    )
    val emitted = steps.messages
    assert(
      emitted.contains("reviewer selection returned no reviewers this round"),
      emitted.mkString("\n")
    )

  test("a selector returning the same entry twice runs it once that round"):
    // Entries carry a `ReviewerId`, so `active.distinctBy(_.id)` collapses an
    // accidental duplicate: the reviewer runs a single time (one session, one
    // scripted output — a second concurrent run would race its session mint and
    // drain its empty iterator).
    val run = freshRun
    import run.given
    val rosterX = new FakeAgent(
      name = "x",
      outputs = List(ReviewResult(List(finding("from-x"))))
    )
    val dupSelector = selector((all, _) => all ++ all)
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = Nil,
          declined = List("from-x" -> "ok"),
          notAProblem = Nil
        )
      )
    )
    val result = reviewAndFixLoop(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(rosterX)),
      reviewerSelection = dupSelector,
      task = titled("duplicate selection"),
      diff = ReviewDiff.InFile("change.diff", Nil)
    )
    assertEquals(rosterX.seenSessions.size, 1)
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("from-x"),
          OpenReason.Declined("ok"),
          None,
          gate = None
        )
      )
    )

  test(
    "fix turn seeds a fresh coder session but not a live one"
  ):
    // The fix turn routes through the durable FlowSession door: on a coder
    // whose backend conversation is fresh/lost it re-applies the recorded seed;
    // on a live one it forwards the fix request verbatim.
    val seed = "SEED-MARKER: you are the fixer for this repo."

    def fixPromptWhen(existsResult: Boolean): String =
      val run = ReviewLoopFixture.run(new EventDispatcher(Nil))
      // Record the coder session's seed under its id ("s", from the fixture).
      run.control.sessionStore.upsert(
        SessionRecord(
          name = "s",
          stage = StagePath.FlowBody,
          id = "s",
          seed = seed,
          resumeWireId = None,
          backend = BackendTag.ClaudeCode
        )
      )
      import run.given
      val coder = seedProbingCoder(
        existsResult = existsResult,
        fixOutcome = FixReply(
          fixed = Nil,
          declined = List("x" -> "ok"),
          notAProblem = Nil
        )
      )
      val reviewer = new FakeAgent(
        name = "r",
        outputs = List(ReviewResult(List(finding("x"))))
      )
      val _ = reviewAndFixLoop(
        coderSession = ReviewLoopFixture.coderSession(coder),
        reviewers = List(asReviewer(reviewer)),
        task = titled("seed check"),
        reviewerSelection = ReviewerSelector.allEveryRound,
        diff = ReviewDiff.InFile("change.diff", Nil)
      )
      coder.seenPrompts.lastOption.getOrElse(fail("the fix turn never ran"))

    val freshPrompt = fixPromptWhen(existsResult = false)
    assert(
      freshPrompt.contains(seed),
      s"a fresh coder session's fix turn must be re-seeded; got: $freshPrompt"
    )
    val livePrompt = fixPromptWhen(existsResult = true)
    assert(
      !livePrompt.contains(seed),
      s"a live coder session's fix turn must NOT be re-seeded; got: $livePrompt"
    )
