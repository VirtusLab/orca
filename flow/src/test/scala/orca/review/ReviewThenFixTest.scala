package orca.review

import orca.testkit.Effects.given
import orca.{Configured, TestRun}
import orca.plan.Title
import orca.events.EventDispatcher
import orca.testkit.TempDirs

class ReviewThenFixTest extends munit.FunSuite:

  // `reviewThenFix` is gated on `InStage` + `WorkspaceWrite` (ADR 0018 §6);
  // mint both for the suite.
  private given orca.InStage = orca.InStage.unsafe
  private given orca.WorkspaceWrite = orca.WorkspaceWrite.unsafe

  /** A control whose lead — and so `ctx.reviewAgent.cheap`, the picker
    * `ReviewerSelector.agentDriven` resolves — is `picker`.
    */
  private def runPicking(
      picker: FakeAgent,
      dispatcher: EventDispatcher = new EventDispatcher(Nil)
  ): TestRun =
    ReviewLoopFixture.run(dispatcher, lead = Some(picker.agent))

  private def picking(names: String*): FakeAgent =
    new FakeAgent("picker", outputs = List(SelectedReviewers(names.toList)))

  test("a finding gets one fix turn and no second review"):
    // Both stubs are scripted for exactly one call, so a second review round or
    // a second fix turn exhausts an iterator and throws.
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val coder =
      new FakeAgent(
        "coder",
        outputs = List(
          FixReply(
            fixed = List("a"),
            declined = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"))
    import run.given
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter)
    )
    assertEquals(result, ReviewOutcome.empty)
    assertEquals(reviewer.seenSessions.size, 1)
    assertEquals(coder.seenSessions.size, 1)

  test("a clean review runs no fix turn"):
    // The coder has no scripted outputs: a fix turn would throw.
    val reviewer = new FakeAgent("quiet", outputs = List(ReviewResult.empty))
    val coder = new FakeAgent("coder")
    val run = runPicking(picking("quiet"))
    import run.given
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing")
    )
    assertEquals(result, ReviewOutcome.empty)
    assert(
      coder.seenSessions.isEmpty,
      "the fixer must not run on a clean review"
    )

  test(
    "declines and titles the fixer never reported on come back with reasons"
  ):
    // Nothing re-reviews the fix turn, so the returned value is the only record
    // of what stayed open — including the title the fixer said nothing about.
    val reviewer = new FakeAgent(
      name = "x",
      outputs = List(
        ReviewResult(
          List(finding("real"), finding("nit"), finding("forgotten"))
        )
      )
    )
    val coder = new FakeAgent(
      name = "coder",
      outputs = List(
        FixReply(
          fixed = List("real"),
          declined = List("nit" -> "deliberate"),
          notAProblem = Nil
        )
      )
    )
    val run = runPicking(picking("x"))
    import run.given
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter)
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
          Title("forgotten"),
          OpenReason.Unaccounted,
          None,
          gate = None
        )
      )
    )

  test("a fixer that fixes nothing halts the pass with the finding recorded"):
    // The pass ends here either way; what changes is the reason the finding
    // carries, and it is the only record of it left.
    val steps = new ReviewLoopFixture.StepCapture
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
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
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter)
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F1"),
          Title("a"),
          OpenReason.Unaccounted,
          None,
          gate = None
        )
      )
    )
    assert(
      steps.messages.contains("Fixer reported no fixes; ending review"),
      steps.messages.mkString("\n")
    )

  test("the announcement promises no review of the fixes, because none comes"):
    // The single pass returns straight after the fix turn, so a line saying
    // another round follows would be false.
    val steps = new ReviewLoopFixture.StepCapture
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val coder =
      new FakeAgent(
        "coder",
        outputs = List(
          FixReply(
            fixed = List("a"),
            declined = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter)
    )
    assert(
      steps.messages.contains(
        "Fixed 1, declined 0, follow-ups 0, not a problem 0"
      ),
      steps.messages.mkString("\n")
    )
    assert(
      steps.messages.contains("Fixes applied; not reviewing again"),
      steps.messages.mkString("\n")
    )

  test("a single pass does not number its round"):
    val steps = new ReviewLoopFixture.StepCapture
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val coder =
      new FakeAgent(
        "coder",
        outputs = List(
          FixReply(
            fixed = List("a"),
            declined = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter)
    )
    assert(
      !steps.messages.exists(_.startsWith("Round ")),
      steps.messages.mkString("\n")
    )

  test("the fixer's edits are formatted before the pass returns"):
    // The formatter appends one line per run: once before the review, once
    // after the fix turn. No round follows to format those edits, and the
    // enclosing stage commits them.
    val counter = TempDirs.dir() / "fmt-count"
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val coder =
      new FakeAgent(
        "coder",
        outputs = List(
          FixReply(
            fixed = List("a"),
            declined = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"))
    import run.given
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      formatCommands = Configured.Use(List(s"echo x >> '$counter'"))
    )
    assertEquals(os.read.lines(counter).size, 2)

  test("a fix that leaves lint failing gets one lint-scoped fix turn"):
    // The lint gate is machine-checkable, so the single pass re-runs it over
    // the fixer's edits and re-drives it once — reviewer findings alone stay
    // single-pass.
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.run(
        steps.dispatcher,
        lead = Some(picking("x").agent)
      )
    import run.given
    val flag = run.context.workDir / "lint-passes"
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    // Scripted for the two calls that reach the summariser — round one and the
    // post-fix re-check; the last check finds the flag and calls no LLM.
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs =
        List(ReviewResult.empty, ReviewResult(List(finding("lint broke"))))
    )
    val fixes = new java.util.concurrent.atomic.AtomicInteger(0)
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = Nil,
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("lint broke"),
          declined = Nil,
          notAProblem = Nil
        )
      ),
      // Only the second, lint-scoped turn repairs the gate.
      onRun = () => if fixes.incrementAndGet() == 2 then os.write(flag, "")
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      lint = Configured.Use(Lint(List(s"test -f '$flag'"), lintAgent.agent))
    )
    assertEquals(result, ReviewOutcome.empty)
    assertEquals(coder.seenSessions.size, 2)
    assert(
      !steps.messages.exists(_.startsWith("warning: still failing")),
      steps.messages.mkString("\n")
    )

  test("lint still failing after its fix turn is surfaced, not looped"):
    // Two fix turns are the whole budget: what still fails lands in the record
    // under a warning, and no third one runs.
    val steps = new ReviewLoopFixture.StepCapture
    val run =
      ReviewLoopFixture.run(
        steps.dispatcher,
        lead = Some(picking("x").agent)
      )
    import run.given
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    // Round one, the post-fix re-check, and the check after the lint-scoped
    // turn all reach the summariser: `false` fails silently every time.
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs = List(
        ReviewResult.empty,
        ReviewResult(List(finding("lint broke"))),
        ReviewResult(List(finding("lint broke")))
      )
    )
    // Two scripted turns: a third would throw.
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = Nil,
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("lint broke"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assertEquals(
      result.openFindings,
      List(
        OpenFinding(
          FindingId("F3"),
          Title("lint broke"),
          OpenReason.CapReached(2),
          None,
          gate = Some(GateSource.Lint)
        )
      )
    )
    assertEquals(coder.seenSessions.size, 2)
    assert(
      steps.messages.exists(
        _.startsWith("warning: still failing after the fix turn: lint —")
      ),
      steps.messages.mkString("\n")
    )

  test("a declined lint finding that still fails is recorded once"):
    // The gate reports the declined finding again: it is one finding, open for
    // what the last fix turn said of it.
    val steps = new ReviewLoopFixture.StepCapture
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val lintBroke = ReviewResult(List(finding("lint broke")))
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs = List(lintBroke, lintBroke)
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = List("lint broke" -> "not mine"),
          notAProblem = Nil
        ),
        FixReply(
          fixed = Nil,
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assertEquals(
      result.openFindings.map(f => (f.title, f.reason)),
      List(
        (Title("lint broke"), OpenReason.Unaccounted)
      )
    )

  test("a reviewer finding rejected as not a problem is returned as rejected"):
    // One scripted reviewer reply: a second review round would throw.
    val run = runPicking(picking("x"))
    import run.given
    val falseAlarm =
      finding("false alarm").copy(location = Some(Location("A.scala", Some(3))))
    val reviewer = new FakeAgent(
      "x",
      outputs = List(ReviewResult(List(finding("a"), falseAlarm)))
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = Nil,
          notAProblem = List("false alarm" -> "handled in B")
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      lint = Configured.Off
    )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        Nil,
        List(
          RejectedFinding(
            FindingId("F2"),
            Title("false alarm"),
            Some(Location("A.scala", Some(3))),
            "handled in B"
          )
        )
      )
    )

  test("a lint finding the fixer only rejected stays open, unre-checked"):
    val run = runPicking(picking("x"))
    import run.given
    val reviewer = new FakeAgent("x", outputs = List(ReviewResult.empty))
    // One scripted summary and one fix turn: a re-check or a second fix turn
    // would throw.
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs = List(ReviewResult(List(finding("lint broke"))))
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
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        List(
          OpenFinding(
            FindingId("F1"),
            Title("lint broke"),
            OpenReason
              .NotAProblemButFailing("a false alarm"),
            None,
            gate = Some(GateSource.Lint)
          )
        ),
        Nil
      )
    )

  private val noVerdicts: FixReply =
    FixReply(fixed = Nil, declined = Nil, notAProblem = Nil)

  private def titledAt(title: String, line: Int): ReviewFinding =
    finding(title).copy(location = Some(Location("A.scala", Some(line))))

  /** A single pass over one reviewer finding, `a`, and what the lint gate
    * reports in the round and in each re-check, with the fixer's turns.
    */
  private def lintPass(
      lintReports: List[List[ReviewFinding]],
      fixTurns: List[FixReply],
      scopeArbiter: orca.agents.Agent[?] = fixNowArbiter,
      dispatcher: EventDispatcher = new EventDispatcher(Nil)
  ): ReviewOutcome =
    val run = runPicking(picking("x"), dispatcher)
    import run.given
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs = lintReports.map(r => ReviewResult(r): Reply)
    )
    val coder = new FakeAgent(
      "coder",
      outputs = fixTurns.map(t => t: Reply)
    )
    reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(scopeArbiter),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )

  test("a lint finding skips triage"):
    val scopeArbiter = arbiter(
      TriageReply(
        followUp = Nil,
        fixNow = List("a" -> "asked for"),
        drop = Nil
      )
    )
    val _ = lintPass(
      lintReports = List(List(titledAt("typo", 4)), Nil),
      fixTurns = List(noVerdicts.copy(fixed = List("a", "typo"))),
      scopeArbiter = scopeArbiter.agent
    )
    val sent = scopeArbiter.seenPrompts.headOption.getOrElse("")
    assert(sent.contains(" a\n") && !sent.contains("typo"), sent)

  /** The scope arbiter's prompt after a single pass on `run` over one reviewer
    * finding, "a", that it triages as a follow-up.
    */
  private def arbiterPromptInStage(run: TestRun): String =
    import run.given
    val scopeArbiter = arbiter(triagedAsFollowUps("a" -> "later"))
    run.control.withStage("review", _ => run.context.git.headCommit()): _ =>
      val _ = reviewThenFix(
        coderSession = ReviewLoopFixture.coderSession(new FakeAgent("coder")),
        reviewers = List(
          asReviewer(
            new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
          )
        ),
        task = titled("do the thing"),
        scopeArbiter = Some(scopeArbiter.agent)
      )
    scopeArbiter.seenPrompts.headOption.getOrElse("")

  test("without a run start the scope arbiter is told its diff is the stage's"):
    val sent = arbiterPromptInStage(
      TestRun.create(
        new EventDispatcher(Nil),
        lead = Some(picking("x").agent),
        startingCommitUsable = false
      )
    )
    assert(
      sent.contains("Everything the current stage has changed") &&
        sent.contains(
          "Earlier stages of this run may have changed code this diff does " +
            "not show"
        ),
      sent
    )

  test("the scope arbiter sees what earlier stages of the run changed"):
    val run = runPicking(picking("x"))
    val runStart =
      run.control.startingCommit.getOrElse(fail("the fixture has no run start"))
    os.write(run.context.workDir / "earlier.txt", "an earlier stage's work")
    assert(run.context.runtimeGit.commit("earlier stage").isRight)
    val sent = arbiterPromptInStage(run)
    assert(
      sent.contains(s"since commit ${runStart.value}") &&
        sent.contains("earlier.txt"),
      sent
    )

  test("a lint finding the fixer declined is gone once lint passes"):
    val result = lintPass(
      lintReports = List(List(titledAt("typo", 4)), Nil),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List("a"),
          declined = List("typo" -> "no access")
        )
      )
    )
    assertEquals(result.openFindings, Nil)

  test("a declined lint finding the gate-scoped turn fixes leaves the record"):
    val typo = List(titledAt("typo", 4))
    val result = lintPass(
      lintReports = List(typo, typo, Nil),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List("a"),
          declined = List("typo" -> "no access")
        ),
        noVerdicts.copy(fixed = List("typo"))
      )
    )
    assertEquals(result.openFindings, Nil)

  test("a single pass whose fixer only rejects returns the rejection"):
    val run = runPicking(picking("x"))
    import run.given
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val coder = new FakeAgent(
      "coder",
      List(
        noVerdicts.copy(notAProblem = List("a" -> "a false alarm"))
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      lint = Configured.Off
    )
    assertEquals(
      (result.openFindings, result.notAProblem),
      (
        Nil,
        List(
          RejectedFinding(FindingId("F1"), Title("a"), None, "a false alarm")
        )
      )
    )

  test("only what the re-check still reports stays open"):
    val stillAt10 = List(titledAt("Lint  Broke", 10))
    val result = lintPass(
      lintReports = List(
        List(titledAt("lint broke", 10), titledAt("lint broke badly", 20)),
        stillAt10
      ),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List("a"),
          notAProblem = List(
            "lint broke" -> "a false alarm",
            "lint broke badly" -> "also a false alarm"
          )
        ),
        noVerdicts
      )
    )
    assertEquals(
      (result.openFindings.map(_.reason), result.notAProblem),
      (
        List(OpenReason.Unaccounted),
        Nil
      )
    )

  test("a rejection the gate-scoped fix turn then fixes leaves the record"):
    val at10 = List(titledAt("lint broke", 10))
    val result = lintPass(
      lintReports = List(at10, at10, Nil),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List("a"),
          notAProblem = List("lint broke" -> "a false alarm")
        ),
        noVerdicts.copy(fixed = List("lint broke"))
      )
    )
    assertEquals(result.notAProblem, Nil)

  test("a failure rejected on both fix turns keeps the last reason"):
    val at10 = List(titledAt("lint broke", 10))
    val result = lintPass(
      lintReports = List(at10, at10),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List("a"),
          notAProblem = List("lint broke" -> "a false alarm")
        ),
        noVerdicts.copy(
          notAProblem = List("lint broke" -> "still a false alarm")
        )
      )
    )
    assertEquals(
      (result.openFindings.map(_.reason), result.notAProblem),
      (List(OpenReason.NotAProblemButFailing("still a false alarm")), Nil)
    )

  test(
    "a rejected failure still reported at another line is open, not rejected"
  ):
    val atLine11 = List(titledAt("lint broke", 11))
    val result = lintPass(
      lintReports = List(List(titledAt("lint broke", 10)), atLine11),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List("a"),
          notAProblem = List("lint broke" -> "a false alarm")
        ),
        noVerdicts
      )
    )
    assertEquals(
      (
        result.openFindings.map(f => (f.location, f.reason)),
        result.notAProblem
      ),
      (
        List(
          (
            Some(Location("A.scala", Some(11))),
            OpenReason.Unaccounted
          )
        ),
        Nil
      )
    )

  test("a failure rejected on both fix turns that still fails is only open"):
    val at10 = List(titledAt("lint broke", 10))
    val rejectsLint =
      noVerdicts.copy(notAProblem = List("lint broke" -> "a false alarm"))
    val result = lintPass(
      lintReports = List(at10, at10),
      fixTurns = List(rejectsLint.copy(fixed = List("a")), rejectsLint)
    )
    assertEquals(
      (result.openFindings.map(_.reason), result.notAProblem),
      (List(OpenReason.NotAProblemButFailing("a false alarm")), Nil)
    )

  test("a finding the second fix turn declines keeps its reason"):
    val typo = List(titledAt("typo", 4))
    val result = lintPass(
      lintReports = List(Nil, typo),
      fixTurns = List(
        noVerdicts.copy(fixed = List("a")),
        noVerdicts.copy(declined = List("typo" -> "no access"))
      )
    )
    assertEquals(
      result.openFindings.map(f => (f.id, f.reason)),
      List(FindingId("F2") -> OpenReason.Declined("no access"))
    )

  test("a second fix turn that fixes nothing ends the pass"):
    val result = lintPass(
      lintReports = List(
        Nil,
        List(titledAt("typo", 4), titledAt("nit", 8))
      ),
      fixTurns = List(
        noVerdicts.copy(fixed = List("a")),
        noVerdicts.copy(
          notAProblem = List(
            "typo" -> "intended",
            "nit" -> "a style choice"
          )
        )
      )
    )
    assertEquals(
      (result.openFindings.map(_.reason), result.notAProblem),
      (
        List(
          OpenReason.NotAProblemButFailing("intended"),
          OpenReason.NotAProblemButFailing("a style choice")
        ),
        Nil
      )
    )

  test("re-running the gates doesn't report an empty reviewer selection"):
    val steps = new ReviewLoopFixture.StepCapture
    val _ = lintPass(
      lintReports = List(Nil, Nil),
      fixTurns = List(noVerdicts.copy(fixed = List("a"))),
      dispatcher = steps.dispatcher
    )
    assert(
      !steps.messages.contains(
        "reviewer selection returned no reviewers this round"
      ),
      steps.messages.mkString("\n")
    )

  test("a pass that ends with lint failing warns, even when nothing was fixed"):
    val steps = new ReviewLoopFixture.StepCapture
    val typo = List(titledAt("typo", 4))
    val _ = lintPass(
      lintReports = List(typo, typo),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List("a"),
          declined = List("typo" -> "not mine")
        ),
        noVerdicts
      ),
      dispatcher = steps.dispatcher
    )
    assert(
      steps.messages.exists(
        _.startsWith("warning: still failing after the fix turn: lint —")
      ),
      steps.messages.mkString("\n")
    )

  test("a lint failure that survives its fix turn points at its location"):
    val steps = new ReviewLoopFixture.StepCapture
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val lintBroke = ReviewFinding(
      title = Title("lint broke"),
      description = "lint broke",
      location = Some(Location("src/main/Foo.scala", Some(7))),
      suggestion = None,
      reopens = None
    )
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs = List(
        ReviewResult.empty,
        ReviewResult(List(lintBroke)),
        ReviewResult(List(lintBroke))
      )
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixReply(
          fixed = List("a"),
          declined = Nil,
          notAProblem = Nil
        ),
        FixReply(
          fixed = List("lint broke"),
          declined = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assert(
      steps.messages.contains(
        s"""Findings still open (1):
           |  - lint broke
           |    at src/main/Foo.scala:7
           |    lint: ${OpenReason.CapReached(2).describe}""".stripMargin
      ),
      steps.messages.mkString("\n")
    )

  test("the reviewer pick is made once"):
    // The picker is scripted for one call; a second would throw. `y` has no
    // outputs, so it must stay unpicked.
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val unpicked = new FakeAgent("y")
    val coder =
      new FakeAgent(
        "coder",
        outputs = List(
          FixReply(
            fixed = List("a"),
            declined = Nil,
            notAProblem = Nil
          )
        )
      )
    val picker = picking("x")
    val run = runPicking(picker)
    import run.given
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer), asReviewer(unpicked)),
      task = titled("do the thing"),
      scopeArbiter = Some(fixNowArbiter)
    )
    assertEquals(picker.seenSessions.size, 1)
