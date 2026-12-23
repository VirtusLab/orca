package orca.review

import orca.plan.Title
import orca.runlog.TestFindingCounter

class RecordedFindingsTest extends munit.FunSuite:

  private val F1 = FindingId("F1")
  private val F2 = FindingId("F2")

  private val reviewers: IdentifiedFinding =
    IdentifiedFinding(F1, gate = None, finding("leaks a handle"))

  private val lints: IdentifiedFinding =
    reviewers.copy(gate = Some(GateSource.Lint))

  /** What a record holds `f` as after `verdict`, having held it open before. */
  private def settled(
      f: IdentifiedFinding,
      verdict: Verdict
  ): RecordedFindings =
    RecordedFindings(List(f.open(OpenReason.Unaccounted)), Nil)
      .settle(List(Decision(f, verdict)))

  private def openOnly(
      f: IdentifiedFinding,
      reason: OpenReason
  ): RecordedFindings =
    RecordedFindings(List(f.open(reason)), Nil)

  test("a reviewer's fixed finding is removed"):
    assertEquals(settled(reviewers, Verdict.Fixed), RecordedFindings.empty)

  test("a gate's fixed finding is removed"):
    assertEquals(settled(lints, Verdict.Fixed), RecordedFindings.empty)

  test("a reviewer's declined finding is open with the fixer's reason"):
    assertEquals(
      settled(reviewers, Verdict.Declined("by design")),
      openOnly(reviewers, OpenReason.Declined("by design"))
    )

  test("a gate's declined finding is open with the fixer's reason"):
    assertEquals(
      settled(lints, Verdict.Declined("by design")),
      openOnly(lints, OpenReason.Declined("by design"))
    )

  test("a reviewer's finding that is not a problem is rejected"):
    assertEquals(
      settled(reviewers, Verdict.NotAProblem("a false alarm")).notAProblem,
      List(reviewers.rejected("a false alarm"))
    )

  test("a gate's finding judged not a problem is open as still failing"):
    assertEquals(
      settled(lints, Verdict.NotAProblem("a false alarm")),
      openOnly(lints, OpenReason.NotAProblemButFailing("a false alarm"))
    )

  test("a follow-up is open as out of scope"):
    assertEquals(
      settled(reviewers, Verdict.FollowUp("not asked for")),
      openOnly(reviewers, OpenReason.OutOfScope("not asked for"))
    )

  test("a reviewer's unanswered finding is open as unaccounted"):
    assertEquals(
      RecordedFindings.empty
        .settle(List(Decision(reviewers, Verdict.Unanswered))),
      openOnly(reviewers, OpenReason.Unaccounted)
    )

  test("a gate's unanswered finding is open as unaccounted"):
    assertEquals(
      RecordedFindings.empty.settle(List(Decision(lints, Verdict.Unanswered))),
      openOnly(lints, OpenReason.Unaccounted)
    )

  test("a verdict on an open finding replaces its entry in place"):
    val other = reviewers.copy(id = F2).open(OpenReason.Unaccounted)
    val recorded =
      RecordedFindings(List(reviewers.open(OpenReason.Unaccounted), other), Nil)
    assertEquals(
      recorded.settle(List(Decision(reviewers, Verdict.Declined("no")))).open,
      List(reviewers.open(OpenReason.Declined("no")), other)
    )

  test("a second rejection replaces the first in place"):
    val other = reviewers.copy(id = F2).rejected("a style choice")
    val recorded =
      RecordedFindings(Nil, List(reviewers.rejected("a false alarm"), other))
    assertEquals(
      recorded
        .settle(List(Decision(reviewers, Verdict.NotAProblem("by design"))))
        .notAProblem,
      List(reviewers.rejected("by design"), other)
    )

  test("a rejected finding left open leaves the rejected list"):
    val recorded =
      RecordedFindings(Nil, List(reviewers.rejected("a false alarm")))
    assertEquals(
      recorded.settle(List(Decision(reviewers, Verdict.Declined("no")))),
      openOnly(reviewers, OpenReason.Declined("no"))
    )

  test("an open finding rejected leaves the open list"):
    assertEquals(
      settled(reviewers, Verdict.NotAProblem("a false alarm")).open,
      Nil
    )

  test("leaving a rejected finding open at the cap moves it"):
    val recorded =
      RecordedFindings(Nil, List(reviewers.rejected("a false alarm")))
    assertEquals(
      recorded.leaveOpen(List(reviewers), OpenReason.CapReached(3)),
      openOnly(reviewers, OpenReason.CapReached(3))
    )

  private def at(file: String, line: Int): Option[Location] =
    Some(Location(file, Some(line)))

  private def open(
      id: String,
      title: String,
      location: Option[Location]
  ): OpenFinding =
    OpenFinding(
      FindingId(id),
      Title(title),
      OpenReason.Unaccounted,
      location,
      gate = None
    )

  private def rejected(
      id: String,
      title: String,
      location: Option[Location]
  ): RejectedFinding =
    RejectedFinding(FindingId(id), Title(title), location, "a false alarm")

  private def seeded(prior: OpenFinding*): List[OpenFinding] =
    RecordedFindings
      .seeds(
        new TestFindingCounter,
        List(ReviewOutcome.empty.copy(openFindings = prior.toList))
      )
      .open

  test("seeds of one defect keep a follow-up's reason against a later decline"):
    val followUp = OpenFinding(
      FindingId("F2"),
      Title("lint broke"),
      OpenReason.OutOfScope("later"),
      at("A.scala", 3),
      gate = None
    )
    assertEquals(
      seeded(followUp, followUp.copy(reason = OpenReason.Declined("no"))),
      List(followUp)
    )

  test("a reviewer's and a gate's finding of one defect stay two seeds"):
    val reviewers = open("F1", "leaks a handle", at("A.scala", 3))
    val lints =
      reviewers.copy(id = FindingId("F2"), gate = Some(GateSource.Lint))
    val seeds = RecordedFindings.seeds(
      new TestFindingCounter,
      List(reviewers, lints).map(f =>
        ReviewOutcome.empty.copy(openFindings = List(f))
      )
    )
    assertEquals(seeds.open.map(_.gate), List(None, Some(GateSource.Lint)))

  test("a flow's own finding is numbered past the other seeds"):
    val custom = OpenFinding.custom(Title("too slow"), "over budget", None)
    assertEquals(
      seeded(custom, open("F4", "leaks a handle", None)).map(_.id),
      List(FindingId("F5"), FindingId("F4"))
    )

  test("a new finding never takes a seed's id when the count was lost"):
    val counter = new TestFindingCounter
    val seeds =
      RecordedFindings.seeds(
        counter,
        List(
          ReviewOutcome.empty.copy(openFindings = List(open("F4", "nit", None)))
        )
      )
    assertEquals(
      IdentifiedFinding
        .reported(
          counter,
          gate = None,
          seeds,
          List(finding("leaks a handle"))
        )
        .map(_.id),
      List(FindingId("F5"))
    )

  test("a rejection two prior reviews carry is seeded once"):
    val prior =
      ReviewOutcome.empty.copy(notAProblem = List(rejected("F1", "typo", None)))
    assertEquals(
      RecordedFindings
        .seeds(new TestFindingCounter, List(prior, prior))
        .notAProblem
        .map(_.id),
      List(FindingId("F1"))
    )

  test("a seeded rejection whose id an open seed has gets a new one"):
    val seeds = RecordedFindings.seeds(
      new TestFindingCounter,
      List(
        ReviewOutcome(
          openFindings = List(open("F1", "nit", None)),
          skipped = None,
          notAProblem = List(rejected("F1", "typo", None))
        )
      )
    )
    assertEquals(
      (seeds.open.map(_.id), seeds.notAProblem.map(_.id)),
      (List(FindingId("F1")), List(FindingId("F2")))
    )
