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
    IdentifiedFinding.reported(counter, origin, open, findings.toList)

  private def idsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    IdentifiedFinding
      .identify(open, reportedBy(FindingOrigin.Reviewer, open, findings*))
      .map(_.id)

  private def gatedIdsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    val lint = FindingOrigin.Gate(GateSource.Lint)
    IdentifiedFinding
      .identify(open, reportedBy(lint, open, findings*))
      .map(_.id)

  test("a finding naming an open id takes it, whatever its title"):
    assertEquals(
      idsOf(
        List(open("F1", "leaks a handle", at("A.scala", 3))),
        reported("stream left open", at("B.scala", 9), Some("F1"))
      ),
      List(FindingId("F1"))
    )

  test("a finding that is an open entry's defect takes its id"):
    assertEquals(
      idsOf(
        List(open("F1", "leaks a handle", at("A.scala", 3))),
        reported("Leaks  a handle", at("A.scala", 3))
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

  test("a stale reopens id still takes the exact defect's id"):
    assertEquals(
      idsOf(
        List(open("F2", "leaks a handle", at("A.scala", 80))),
        reported("leaks a handle", at("A.scala", 80), Some("F1"))
      ),
      List(FindingId("F2"))
    )

  test("one round's findings sharing title and location share an id"):
    assertEquals(
      idsOf(
        Nil,
        reported("missing test", at("A.scala", 1)),
        reported("missing test", at("B.scala", 1)),
        reported("missing test", at("A.scala", 1))
      ),
      List(FindingId("F11"), FindingId("F12"), FindingId("F11"))
    )

  test("a copy of a defect without `reopens` shares the id another names"):
    assertEquals(
      idsOf(
        List(open("F1", "leaks a handle", at("A.scala", 3))),
        reported("stream left open", at("A.scala", 7)),
        reported("stream left open", at("A.scala", 7), Some("F1"))
      ),
      List(FindingId("F1"), FindingId("F1"))
    )

  test(
    "an entry one finding names and another matches exactly goes to the namer"
  ):
    assertEquals(
      idsOf(
        List(open("F1", "missing null check", at("Foo.scala", 50))),
        reported("null deref in parse", at("Foo.scala", 9), Some("F1")),
        reported("missing null check", at("Foo.scala", 50))
      ),
      List(FindingId("F1"), FindingId("F11"))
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

  test("a gate's finding loses an entry a reviewer's finding reopens"):
    val entries = List(open("F1", "unused import", at("A.scala", 3)))
    val ids = IdentifiedFinding
      .identify(
        entries,
        reportedBy(
          FindingOrigin.Reviewer,
          entries,
          reported("unused import", at("A.scala", 9), Some("F1"))
        ) ++ reportedBy(
          FindingOrigin.Gate(GateSource.Lint),
          entries,
          reported("unused import", at("A.scala", 7))
        )
      )
      .map(_.id)
    assertEquals(ids, List(FindingId("F1"), FindingId("F11")))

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
    IdentifiedFinding.seeds(new TestFindingCounter, prior.toList)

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
      IdentifiedFinding.seeds(counter, List(open("F4", "nit", None)))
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
