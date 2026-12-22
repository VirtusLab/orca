package orca.review

import orca.plan.Title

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

  private def idsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    IdentifiedFinding
      .identify(
        open = open,
        findings = KeyedFinding
          .forAgent(testRound(2), 0, FindingOrigin.Reviewer, findings.toList)
      )
      .map(_.id)

  private def gatedIdsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    IdentifiedFinding
      .identify(
        open = open,
        findings = KeyedFinding
          .forAgent(
            testRound(2),
            0,
            FindingOrigin.Gate(GateSource.Lint),
            findings.toList
          )
      )
      .map(_.id)

  test("a finding naming an open id takes it, whatever its title"):
    assertEquals(
      idsOf(
        List(open("abc12345.R1.I1.1", "leaks a handle", at("A.scala", 3))),
        reported("stream left open", at("B.scala", 9), Some("abc12345.R1.I1.1"))
      ),
      List(FindingId("abc12345.R1.I1.1"))
    )

  test("a finding that is an open entry's defect takes its id"):
    assertEquals(
      idsOf(
        List(open("abc12345.R1.I1.1", "leaks a handle", at("A.scala", 3))),
        reported("Leaks  a handle", at("A.scala", 3))
      ),
      List(FindingId("abc12345.R1.I1.1"))
    )

  test("a reviewer's same-title finding at another line is a new finding"):
    // A rejected finding re-reported beside an unrelated follow-up must not
    // take the follow-up's id.
    assertEquals(
      idsOf(
        List(
          OpenFinding(
            FindingId("abc12345.R1.I1.2"),
            Title("leaks a handle"),
            OpenReason.OutOfScope("later"),
            at("A.scala", 50)
          )
        ),
        reported("leaks a handle", at("A.scala", 21))
      ),
      List(FindingId("abc12345.R2.I1.1"))
    )

  test("a stale reopens id still takes the exact defect's id"):
    assertEquals(
      idsOf(
        List(open("abc12345.R1.I1.2", "leaks a handle", at("A.scala", 80))),
        reported("leaks a handle", at("A.scala", 80), Some("abc12345.R1.I1.1"))
      ),
      List(FindingId("abc12345.R1.I1.2"))
    )

  test("one round's findings sharing title and location share an id"):
    assertEquals(
      idsOf(
        Nil,
        reported("missing test", at("A.scala", 1)),
        reported("missing test", at("B.scala", 1)),
        reported("missing test", at("A.scala", 1))
      ),
      List(
        FindingId("abc12345.R2.I1.1"),
        FindingId("abc12345.R2.I1.2"),
        FindingId("abc12345.R2.I1.1")
      )
    )

  test("a copy of a defect without `reopens` shares the id another names"):
    assertEquals(
      idsOf(
        List(open("abc12345.R1.I1.1", "leaks a handle", at("A.scala", 3))),
        reported("stream left open", at("A.scala", 7)),
        reported("stream left open", at("A.scala", 7), Some("abc12345.R1.I1.1"))
      ),
      List(FindingId("abc12345.R1.I1.1"), FindingId("abc12345.R1.I1.1"))
    )

  test(
    "an entry one finding names and another matches exactly goes to the namer"
  ):
    assertEquals(
      idsOf(
        List(
          open("abc12345.R1.I1.1", "missing null check", at("Foo.scala", 50))
        ),
        reported(
          "null deref in parse",
          at("Foo.scala", 9),
          Some("abc12345.R1.I1.1")
        ),
        reported("missing null check", at("Foo.scala", 50))
      ),
      List(FindingId("abc12345.R1.I1.1"), FindingId("abc12345.R2.I1.2"))
    )

  test("a gate's finding moved to another line in its file keeps its id"):
    assertEquals(
      gatedIdsOf(
        List(open("abc12345.R1.I1.1", "unused import", at("A.scala", 3))),
        reported("unused import", at("A.scala", 7))
      ),
      List(FindingId("abc12345.R1.I1.1"))
    )

  test("two gate findings with an entry's title in its file share no id"):
    assertEquals(
      gatedIdsOf(
        List(open("abc12345.R1.I1.1", "unused import", at("A.scala", 3))),
        reported("unused import", at("A.scala", 7)),
        reported("unused import", at("A.scala", 9))
      ),
      List(FindingId("abc12345.R2.I1.1"), FindingId("abc12345.R2.I1.2"))
    )

  test("a gate's finding loses an entry a reviewer's finding reopens"):
    val ids = IdentifiedFinding
      .identify(
        open =
          List(open("abc12345.R1.I1.1", "unused import", at("A.scala", 3))),
        findings = KeyedFinding.forAgent(
          testRound(2),
          0,
          FindingOrigin.Reviewer,
          List(
            reported(
              "unused import",
              at("A.scala", 9),
              Some("abc12345.R1.I1.1")
            )
          )
        ) ++ KeyedFinding.forAgent(
          testRound(2),
          1,
          FindingOrigin.Gate(GateSource.Lint),
          List(reported("unused import", at("A.scala", 7)))
        )
      )
      .map(_.id)
    assertEquals(
      ids,
      List(FindingId("abc12345.R1.I1.1"), FindingId("abc12345.R2.I2.1"))
    )

  test("a gate's finding with an entry's title in another file is new"):
    assertEquals(
      gatedIdsOf(
        List(open("abc12345.R1.I1.1", "unused import", at("A.scala", 3))),
        reported("unused import", at("B.scala", 3))
      ),
      List(FindingId("abc12345.R2.I1.1"))
    )

  test("a gate's finding matching two entries' title in its file is new"):
    assertEquals(
      gatedIdsOf(
        List(
          open("abc12345.R1.I1.1", "unused import", at("A.scala", 3)),
          open("abc12345.R1.I1.2", "unused import", at("A.scala", 5))
        ),
        reported("unused import", at("A.scala", 9))
      ),
      List(FindingId("abc12345.R2.I1.1"))
    )

  test("seeds of one defect keep a follow-up's reason against a later decline"):
    val followUp = OpenFinding(
      FindingId("abc12345.R1.I2.1"),
      Title("lint broke"),
      OpenReason.OutOfScope("later"),
      at("A.scala", 3)
    )
    assertEquals(
      IdentifiedFinding.withSeedIds(
        LoopTag("abc12345"),
        List(followUp, followUp.copy(reason = OpenReason.Declined("no")))
      ),
      List(followUp.copy(id = FindingId("abc12345.S1")))
    )
