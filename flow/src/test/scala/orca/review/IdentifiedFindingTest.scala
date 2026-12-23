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
    OpenFinding(FindingId(id), Title(title), OpenReason.NoFixes, location)

  private def reported(
      title: String,
      location: Option[Location],
      reopens: Option[String] = None
  ): ReviewFinding =
    finding(title).copy(
      location = location,
      reopens = reopens.map(FindingId(_))
    )

  /** `findings` as `origin` reports them against `open`, new ones numbered from 11.
    */
  private def reportedBy(
      origin: FindingOrigin,
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[IdentifiedFinding] =
    val counter = new TestFindingCounter
    counter.skipTo(10)
    IdentifiedFinding.reported(
      counter,
      origin,
      RecordedFindings(open, Nil),
      findings.toList
    )

  private def idsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    IdentifiedFinding
      .identify(
        RecordedFindings(open, Nil),
        reportedBy(FindingOrigin.Reviewer, open, findings*)
      )
      .map(_.id)

  private def gatedIdsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    val lint = FindingOrigin.Gate(GateSource.Lint)
    IdentifiedFinding
      .identify(RecordedFindings(open, Nil), reportedBy(lint, open, findings*))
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
            at("A.scala", 50)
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
    val merged = IdentifiedFinding.identify(
      RecordedFindings(entries, Nil),
      reportedBy(
        FindingOrigin.Reviewer,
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
          List(FindingOrigin.Reviewer),
          first.copy(description = """opened in parse
              |
              |Also reported as: handle leaks at B.scala:3
              |never closed on error
              |suggestion: use a finally block""".stripMargin)
        )
      )
    )

  test("a gate's finding merged with a reviewer's keeps the gate's title"):
    // The next round finds the gate's failure by its title.
    val entries = List(open("F1", "unused import", at("A.scala", 3)))
    val lint = FindingOrigin.Gate(GateSource.Lint)
    val merged = IdentifiedFinding.identify(
      RecordedFindings(entries, Nil),
      reportedBy(
        FindingOrigin.Reviewer,
        entries,
        reported("import not needed", at("A.scala", 3), Some("F1"))
      ) ++ reportedBy(
        lint,
        entries,
        reported("unused import", at("A.scala", 3))
      )
    )
    assertEquals(
      merged.map(f => (f.id, f.finding.title, f.origins)),
      List(
        (
          FindingId("F1"),
          Title("unused import"),
          List(FindingOrigin.Reviewer, lint)
        )
      )
    )

  test("a gate's finding at an entry's location wins it from one that moved"):
    assertEquals(
      gatedIdsOf(
        List(open("F1", "unused import", at("A.scala", 3))),
        reported("unused import", at("A.scala", 3)),
        reported("unused import", at("A.scala", 9))
      ),
      List(FindingId("F1"), FindingId("F12"))
    )

  test("a gate's finding moved to another line in its file keeps its id"):
    assertEquals(
      gatedIdsOf(
        List(open("F1", "unused import", at("A.scala", 3))),
        reported("unused import", at("A.scala", 7))
      ),
      List(FindingId("F1"))
    )

  test("two gate findings with an entry's title in its file share no id"):
    assertEquals(
      gatedIdsOf(
        List(open("F1", "unused import", at("A.scala", 3))),
        reported("unused import", at("A.scala", 7)),
        reported("unused import", at("A.scala", 9))
      ),
      List(FindingId("F11"), FindingId("F12"))
    )

  test("a gate's finding with an entry's title in another file is new"):
    assertEquals(
      gatedIdsOf(
        List(open("F1", "unused import", at("A.scala", 3))),
        reported("unused import", at("B.scala", 3))
      ),
      List(FindingId("F11"))
    )

  test("a gate's finding matching two entries' title in its file is new"):
    assertEquals(
      gatedIdsOf(
        List(
          open("F1", "unused import", at("A.scala", 3)),
          open("F2", "unused import", at("A.scala", 5))
        ),
        reported("unused import", at("A.scala", 9))
      ),
      List(FindingId("F11"))
    )

  test("a finding naming an open id is reported under it"):
    // What the screen shows before the round is over.
    val entries = List(open("F1", "leaks a handle", at("A.scala", 3)))
    assertEquals(
      reportedBy(
        FindingOrigin.Reviewer,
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
      at("A.scala", 3)
    )
    assertEquals(
      seeded(followUp, followUp.copy(reason = OpenReason.Declined("no"))),
      List(followUp)
    )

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
          FindingOrigin.Reviewer,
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
          FindingOrigin.Reviewer,
          recorded,
          List(reported("stream left open", None, Some("F1")))
        )
        .map(_.id),
      List(FindingId("F1"))
    )

  private def lintIdAgainst(recorded: RecordedFindings): List[FindingId] =
    IdentifiedFinding
      .identify(
        recorded,
        reportedBy(
          FindingOrigin.Gate(GateSource.Lint),
          Nil,
          reported("unused import", at("A.scala", 7))
        )
      )
      .map(_.id)

  test("a gate's finding takes the id of the rejected one it repeats"):
    assertEquals(
      lintIdAgainst(
        RecordedFindings(
          Nil,
          List(rejected("F1", "unused import", at("A.scala", 3)))
        )
      ),
      List(FindingId("F1"))
    )

  test("a gate's finding repeats an open entry rather than a rejected one"):
    assertEquals(
      lintIdAgainst(
        RecordedFindings(
          List(open("F1", "unused import", at("A.scala", 7))),
          List(rejected("F2", "unused import", at("A.scala", 7)))
        )
      ),
      List(FindingId("F1"))
    )

  test("a gate's finding repeats a rejected one at its place, not an open one"):
    assertEquals(
      lintIdAgainst(
        RecordedFindings(
          List(open("F1", "unused import", at("A.scala", 3))),
          List(rejected("F2", "unused import", at("A.scala", 7)))
        )
      ),
      List(FindingId("F2"))
    )

  test("a gate's moved finding repeats an open entry before a rejected one"):
    assertEquals(
      lintIdAgainst(
        RecordedFindings(
          List(open("F1", "unused import", at("A.scala", 3))),
          List(rejected("F2", "unused import", at("A.scala", 5)))
        )
      ),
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
