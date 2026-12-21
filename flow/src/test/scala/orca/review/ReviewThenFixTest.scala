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
          FixOutcome(
            fixed = List(Title("a")),
            declined = Nil,
            outOfScope = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"))
    import run.given
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing")
    )
    assertEquals(result, OpenFindings.empty)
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
    assertEquals(result, OpenFindings.empty)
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
        FixOutcome(
          fixed = List(Title("real")),
          declined = List(DeclinedFinding(Title("nit"), "deliberate")),
          outOfScope = Nil,
          notAProblem = Nil
        )
      )
    )
    val run = runPicking(picking("x"))
    import run.given
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing")
    )
    assertEquals(
      result.findings,
      List(
        OpenFinding(
          FindingId("R1.I1.2"),
          Title("nit"),
          OpenReason.Declined("deliberate"),
          None
        ),
        OpenFinding(
          FindingId("R1.I1.3"),
          Title("forgotten"),
          OpenReason.Unaccounted,
          None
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
          FixOutcome(
            fixed = Nil,
            declined = Nil,
            outOfScope = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing")
    )
    assertEquals(
      result.findings,
      List(
        OpenFinding(FindingId("R1.I1.1"), Title("a"), OpenReason.NoFixes, None)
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
          FixOutcome(
            fixed = List(Title("a")),
            declined = Nil,
            outOfScope = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing")
    )
    assert(
      steps.messages.contains(
        "Fixed 1, declined 0, out of scope 0, not a problem 0"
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
          FixOutcome(
            fixed = List(Title("a")),
            declined = Nil,
            outOfScope = Nil,
            notAProblem = Nil
          )
        )
      )
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing")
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
          FixOutcome(
            fixed = List(Title("a")),
            declined = Nil,
            outOfScope = Nil,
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
        FixOutcome(
          fixed = List(Title("a")),
          declined = Nil,
          outOfScope = Nil,
          notAProblem = Nil
        ),
        FixOutcome(
          fixed = List(Title("lint broke")),
          declined = Nil,
          outOfScope = Nil,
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
      lint = Configured.Use(Lint(List(s"test -f '$flag'"), lintAgent.agent))
    )
    assertEquals(result, OpenFindings.empty)
    assertEquals(coder.seenSessions.size, 2)
    assert(
      !steps.messages.exists(_.startsWith("warning: still failing")),
      steps.messages.mkString("\n")
    )

  test("lint still failing after its fix turn is surfaced, not looped"):
    // One re-drive is the whole budget: what still fails lands in the record
    // under a warning, and no third fix turn runs.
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
        FixOutcome(
          fixed = List(Title("a")),
          declined = Nil,
          outOfScope = Nil,
          notAProblem = Nil
        ),
        FixOutcome(
          fixed = List(Title("lint broke")),
          declined = Nil,
          outOfScope = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assertEquals(
      result.findings,
      List(
        OpenFinding(
          FindingId("R3.I1.1"),
          Title("lint broke"),
          OpenReason.StillFailing(List("lint")),
          None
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
    // The re-check reports the same lint finding the fixer declined; it is one
    // finding, now open because lint still fails.
    val steps = new ReviewLoopFixture.StepCapture
    val run = runPicking(picking("x"), steps.dispatcher)
    import run.given
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val lintBroke = ReviewResult(List(finding("lint broke")))
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs = List(lintBroke, lintBroke, lintBroke)
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixOutcome(
          fixed = List(Title("a")),
          declined = List(DeclinedFinding(Title("lint broke"), "not mine")),
          outOfScope = Nil,
          notAProblem = Nil
        ),
        FixOutcome(
          fixed = Nil,
          declined = Nil,
          outOfScope = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assertEquals(
      result.findings,
      List(
        OpenFinding(
          FindingId("R1.I2.1"),
          Title("lint broke"),
          OpenReason.StillFailing(List("lint")),
          None
        )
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
        FixOutcome(
          fixed = List(Title("a")),
          declined = Nil,
          outOfScope = Nil,
          notAProblem =
            List(DeclinedFinding(Title("false alarm"), "handled in B"))
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      lint = Configured.Off
    )
    assertEquals(
      (result.findings, result.notAProblem),
      (
        Nil,
        List(
          RejectedFinding(
            Title("false alarm"),
            Some(Location("A.scala", Some(3))),
            "handled in B"
          )
        )
      )
    )

  test("a rejection-only fix turn still ends the pass after one round"):
    val run = runPicking(picking("x"))
    import run.given
    // One scripted reviewer reply: a second review round would throw.
    val reviewer = new FakeAgent(
      "x",
      outputs = List(ReviewResult(List(finding("false alarm"))))
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixOutcome(
          fixed = Nil,
          declined = Nil,
          outOfScope = Nil,
          notAProblem =
            List(DeclinedFinding(Title("false alarm"), "handled in B"))
        )
      )
    )
    // One clean result: a re-check after the turn would fail the test.
    val check = new ScriptedCheck("bench", List(ReviewResult.empty))
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      lint = Configured.Off,
      checks = List(check)
    )
    assertEquals((reviewer.seenSessions.size, check.exhausted), (1, true))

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
        FixOutcome(
          fixed = Nil,
          declined = Nil,
          outOfScope = Nil,
          notAProblem =
            List(DeclinedFinding(Title("lint broke"), "a false alarm"))
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assertEquals(
      (result.findings, result.notAProblem),
      (
        List(
          OpenFinding(
            FindingId("R1.I2.1"),
            Title("lint broke"),
            OpenReason.NotAProblemButFailing(List("lint"), "a false alarm"),
            None
          )
        ),
        Nil
      )
    )

  test("a follow-up the gate-scoped fix turn fixed leaves the record"):
    val run = runPicking(picking("x"))
    import run.given
    val reviewer = new FakeAgent("x", outputs = List(ReviewResult.empty))
    val lintBroke = ReviewResult(List(finding("lint broke")))
    val lintAgent = new FakeAgent(
      "lint-summariser",
      outputs = List(
        ReviewResult(List(finding("lint broke"), finding("typo"))),
        lintBroke,
        ReviewResult.empty
      )
    )
    val coder = new FakeAgent(
      "coder",
      outputs = List(
        FixOutcome(
          fixed = List(Title("typo")),
          declined = Nil,
          outOfScope = List(DeclinedFinding(Title("lint broke"), "later")),
          notAProblem = Nil
        ),
        FixOutcome(
          fixed = List(Title("lint broke")),
          declined = Nil,
          outOfScope = Nil,
          notAProblem = Nil
        )
      )
    )
    val result = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assertEquals(result.findings, Nil)

  private val noVerdicts: FixOutcome =
    FixOutcome(fixed = Nil, declined = Nil, outOfScope = Nil, notAProblem = Nil)

  private def titledAt(title: String, line: Int): ReviewFinding =
    finding(title).copy(location = Some(Location("A.scala", Some(line))))

  /** A single pass over one reviewer finding, `a`, and what the lint gate
    * reports in the round and in each re-check, with the fixer's turns.
    */
  private def lintPass(
      lintReports: List[List[ReviewFinding]],
      fixTurns: List[FixOutcome]
  ): OpenFindings =
    val run = runPicking(picking("x"))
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
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )

  test("a re-check overrides only the rejection it still reports"):
    // Lint's keys follow the reviewer's: I2.1 is line 10, I2.2 line 20.
    val stillAt10 = List(titledAt("Lint  Broke", 10))
    val result = lintPass(
      lintReports = List(
        List(titledAt("lint broke", 10), titledAt("lint broke", 20)),
        stillAt10,
        stillAt10
      ),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("I1.1")),
          notAProblem = List(
            DeclinedFinding(Title("I2.1"), "a false alarm"),
            DeclinedFinding(Title("I2.2"), "also a false alarm")
          )
        ),
        noVerdicts
      )
    )
    assertEquals(
      (result.findings.map(_.reason), result.notAProblem),
      (
        List(OpenReason.StillFailing(List("lint"))),
        List(
          RejectedFinding(
            Title("lint broke"),
            Some(Location("A.scala", Some(20))),
            "also a false alarm"
          )
        )
      )
    )

  test("a gate-scoped fix closes a follow-up whose line moved"):
    val result = lintPass(
      lintReports = List(
        List(titledAt("unused import", 10)),
        List(titledAt("unused import", 80)),
        Nil
      ),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          outOfScope = List(DeclinedFinding(Title("unused import"), "later"))
        ),
        noVerdicts.copy(fixed = List(Title("unused import")))
      )
    )
    assertEquals(result.findings, Nil)

  test(
    "a follow-up the gate-scoped fix turn leaves unmentioned keeps its reason"
  ):
    val at10 = List(titledAt("unused import", 10))
    val result = lintPass(
      lintReports = List(at10, at10, at10),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          outOfScope = List(DeclinedFinding(Title("unused import"), "later"))
        ),
        noVerdicts
      )
    )
    assertEquals(
      result.findings.map(_.reason),
      List(OpenReason.OutOfScope("later"))
    )

  test("a gate-scoped follow-up that still fails stays a follow-up"):
    val typo = List(titledAt("typo", 4))
    val result = lintPass(
      lintReports = List(Nil, typo, typo),
      fixTurns = List(
        noVerdicts.copy(fixed = List(Title("a"))),
        noVerdicts.copy(
          outOfScope = List(DeclinedFinding(Title("typo"), "later"))
        )
      )
    )
    assertEquals(
      result.findings.map(_.reason),
      List(OpenReason.OutOfScope("later"))
    )

  test("a rejection the gate-scoped fix turn then fixes leaves the record"):
    val at10 = List(titledAt("lint broke", 10))
    val result = lintPass(
      lintReports = List(at10, at10, Nil),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          notAProblem = List(DeclinedFinding(Title("I2.1"), "a false alarm"))
        ),
        noVerdicts.copy(fixed = List(Title("lint broke")))
      )
    )
    assertEquals(result.notAProblem, Nil)

  test("a rejection the gate-scoped fix turn rejects again is listed once"):
    val at10 = List(titledAt("lint broke", 10))
    val result = lintPass(
      lintReports = List(at10, at10, List(titledAt("lint broke", 11))),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          notAProblem = List(DeclinedFinding(Title("I2.1"), "a false alarm"))
        ),
        noVerdicts.copy(
          notAProblem =
            List(DeclinedFinding(Title("lint broke"), "still a false alarm"))
        )
      )
    )
    assertEquals(
      result.notAProblem.map(_.reason),
      List("still a false alarm")
    )

  test("a re-check at another line keeps the rejection"):
    val atLine11 = List(titledAt("lint broke", 11))
    val result = lintPass(
      lintReports = List(List(titledAt("lint broke", 10)), atLine11, atLine11),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          notAProblem =
            List(DeclinedFinding(Title("lint broke"), "a false alarm"))
        ),
        noVerdicts
      )
    )
    assertEquals(
      (
        result.findings.map(f => (f.location, f.reason)),
        result.notAProblem.map(_.location)
      ),
      (
        List(
          (
            Some(Location("A.scala", Some(11))),
            OpenReason.StillFailing(List("lint"))
          )
        ),
        List(Some(Location("A.scala", Some(10))))
      )
    )

  test("the last re-check overrides a gate-scoped rejection"):
    val result = lintPass(
      lintReports = List(
        Nil,
        List(titledAt("typo", 4), titledAt("nit", 8)),
        List(titledAt("typo", 4))
      ),
      fixTurns = List(
        noVerdicts.copy(fixed = List(Title("a"))),
        noVerdicts.copy(
          notAProblem = List(
            DeclinedFinding(Title("typo"), "intended"),
            DeclinedFinding(Title("nit"), "a style choice")
          )
        )
      )
    )
    assertEquals(
      (result.findings.map(_.reason), result.notAProblem),
      (
        List(OpenReason.StillFailing(List("lint"))),
        List(
          RejectedFinding(
            Title("nit"),
            Some(Location("A.scala", Some(8))),
            "a style choice"
          )
        )
      )
    )

  test("a gate-scoped rejection of a follow-up resolves it"):
    val typo = List(titledAt("typo", 4))
    val result = lintPass(
      lintReports = List(typo, typo, Nil),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          outOfScope = List(DeclinedFinding(Title("typo"), "later"))
        ),
        noVerdicts.copy(
          notAProblem = List(DeclinedFinding(Title("typo"), "intended"))
        )
      )
    )
    assertEquals(
      (result.findings, result.notAProblem),
      (
        Nil,
        List(
          RejectedFinding(
            Title("typo"),
            Some(Location("A.scala", Some(4))),
            "intended"
          )
        )
      )
    )

  test("a gate-scoped decline of a follow-up that still fails replaces it"):
    val typo = List(titledAt("typo", 4))
    val result = lintPass(
      lintReports = List(typo, typo, typo),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          outOfScope = List(DeclinedFinding(Title("typo"), "later"))
        ),
        noVerdicts.copy(
          declined = List(DeclinedFinding(Title("typo"), "needs a rename"))
        )
      )
    )
    assertEquals(
      result.findings.map(_.reason),
      List(OpenReason.StillFailing(List("lint")))
    )

  test(
    "a gate-scoped out-of-scope verdict on a finding lint then clears drops it"
  ):
    val typo = List(titledAt("typo", 4))
    val result = lintPass(
      lintReports = List(typo, typo, Nil),
      fixTurns = List(
        noVerdicts.copy(
          fixed = List(Title("a")),
          declined = List(DeclinedFinding(Title("typo"), "no access"))
        ),
        noVerdicts.copy(
          outOfScope = List(DeclinedFinding(Title("typo"), "later"))
        )
      )
    )
    assertEquals(result.findings, Nil)

  test("the single-pass fixer is handed the caller's user request"):
    val run = runPicking(picking("x"))
    import run.given
    val reviewer =
      new FakeAgent("x", outputs = List(ReviewResult(List(finding("a")))))
    val coder =
      new FakeAgent("coder", List(noVerdicts.copy(fixed = List(Title("a")))))
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      userRequest = Some("make the widget blue"),
      lint = Configured.Off
    )
    val sent = coder.seenPrompts.headOption.getOrElse("")
    assert(
      sent.contains("The user's request for this run:\nmake the widget blue"),
      sent
    )

  test("a lint failure that survives its fix turn points at its location"):
    // The re-lint runs after the round, so its findings are the ones the
    // round's own location index cannot hold.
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
        FixOutcome(
          fixed = List(Title("a")),
          declined = Nil,
          outOfScope = Nil,
          notAProblem = Nil
        ),
        FixOutcome(
          fixed = List(Title("lint broke")),
          declined = Nil,
          outOfScope = Nil,
          notAProblem = Nil
        )
      )
    )
    val _ = reviewThenFix(
      coderSession = ReviewLoopFixture.coderSession(coder),
      reviewers = List(asReviewer(reviewer)),
      task = titled("do the thing"),
      lint = Configured.Use(Lint(List("false"), lintAgent.agent))
    )
    assert(
      steps.messages.contains(
        s"""Findings still open (1):
           |  - lint broke
           |    at src/main/Foo.scala:7
           |    ${OpenReason.StillFailing(List("lint")).describe}""".stripMargin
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
          FixOutcome(
            fixed = List(Title("a")),
            declined = Nil,
            outOfScope = Nil,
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
      task = titled("do the thing")
    )
    assertEquals(picker.seenSessions.size, 1)
