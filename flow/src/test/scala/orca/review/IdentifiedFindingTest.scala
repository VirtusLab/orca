package orca.review

import orca.plan.Title
import orca.runlog.TestFindingCounter

class IdentifiedFindingTest extends munit.FunSuite:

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

  private def reported(
      title: String,
      location: Option[Location],
      reopens: Option[String] = None
  ): ReviewFinding =
    finding(title).copy(
      location = location,
      reopens = reopens.map(FindingId(_))
    )

  /** `findings` as a reviewer reports them against `open`, new ones numbered
    * from 11.
    */
  private def reportedBy(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[IdentifiedFinding] =
    val counter = new TestFindingCounter
    counter.skipTo(10)
    IdentifiedFinding.reported(
      counter,
      gate = None,
      RecordedFindings(open, Nil),
      findings.toList
    )

  private def idsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    IdentifiedFinding
      .mergeById(reportedBy(open, findings*))
      .map(_.id)

  test("a finding naming an open id takes it, whatever its title"):
    assertEquals(
      idsOf(
        List(open("F1", "leaks a handle", at("A.scala", 3))),
        reported("stream left open", at("B.scala", 9), Some("F1"))
      ),
      List(FindingId("F1"))
    )

  test("a reviewer's same-title finding at another line is a new finding"):
    // A rejected finding re-reported beside an unrelated follow-up must not
    // take the follow-up's id.
    assertEquals(
      idsOf(
        List(
          OpenFinding(
            FindingId("F2"),
            Title("leaks a handle"),
            OpenReason.OutOfScope("later"),
            at("A.scala", 50),
            gate = None
          )
        ),
        reported("leaks a handle", at("A.scala", 21))
      ),
      List(FindingId("F11"))
    )

  test("a finding naming an id that isn't recorded is new"):
    assertEquals(
      idsOf(
        List(open("F2", "leaks a handle", at("A.scala", 80))),
        reported("leaks a handle", at("A.scala", 80), Some("F1"))
      ),
      List(FindingId("F11"))
    )

  test("two findings naming one open id become one, with both descriptions"):
    val entries = List(open("F1", "leaks a handle", at("A.scala", 3)))
    val first = reported("stream left open", at("A.scala", 7), Some("F1"))
    val second = ReviewFinding(
      title = Title("handle leaks"),
      description = "never closed on error",
      location = at("B.scala", 3),
      suggestion = Some("use a finally block"),
      reopens = Some(FindingId("F1"))
    )
    val merged = IdentifiedFinding.mergeById(
      reportedBy(
        entries,
        first.copy(description = "opened in parse"),
        second
      )
    )
    assertEquals(
      merged,
      List(
        IdentifiedFinding(
          FindingId("F1"),
          gate = None,
          first.copy(description = """opened in parse
              |
              |Also reported as: handle leaks at B.scala:3
              |never closed on error
              |suggestion: use a finally block""".stripMargin)
        )
      )
    )

  test("a finding naming an open id is reported under it"):
    // What the screen shows before the round is over.
    val entries = List(open("F1", "leaks a handle", at("A.scala", 3)))
    assertEquals(
      reportedBy(
        entries,
        reported("stream left open", at("B.scala", 9), Some("F1"))
      ).map(_.id),
      List(FindingId("F1"))
    )

  private def seeded(prior: OpenFinding*): List[OpenFinding] =
    IdentifiedFinding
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
    val seeds = IdentifiedFinding.seeds(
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
      IdentifiedFinding.seeds(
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

  private def rejected(
      id: String,
      title: String,
      location: Option[Location]
  ): RejectedFinding =
    RejectedFinding(FindingId(id), Title(title), location, "a false alarm")

  test("a finding naming a rejected id takes it"):
    val recorded =
      RecordedFindings(Nil, List(rejected("F1", "leaks a handle", None)))
    assertEquals(
      IdentifiedFinding
        .reported(
          new TestFindingCounter,
          gate = None,
          recorded,
          List(reported("stream left open", None, Some("F1")))
        )
        .map(_.id),
      List(FindingId("F1"))
    )

  test("a rejection two prior reviews carry is seeded once"):
    val prior =
      ReviewOutcome.empty.copy(notAProblem = List(rejected("F1", "typo", None)))
    assertEquals(
      IdentifiedFinding
        .seeds(new TestFindingCounter, List(prior, prior))
        .notAProblem
        .map(_.id),
      List(FindingId("F1"))
    )

  test("a seeded rejection whose id an open seed has gets a new one"):
    val seeds = IdentifiedFinding.seeds(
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
