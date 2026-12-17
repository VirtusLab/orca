package orca.review

import orca.plan.Title

class IdentifiedFindingTest extends munit.FunSuite:

  private def open(id: String, title: String, file: String): OpenFinding =
    OpenFinding(
      FindingId(id),
      Title(title),
      OpenReason.NoFixes,
      Some(Location(file, None))
    )

  private def reported(
      title: String,
      file: String,
      reopens: Option[String] = None
  ): ReviewFinding =
    finding(title).copy(
      location = Some(Location(file, None)),
      reopens = reopens.map(FindingId(_))
    )

  private def idsOf(
      open: List[OpenFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    idsWithRejected(open, Nil, findings*)

  private def idsWithRejected(
      open: List[OpenFinding],
      rejected: List[RejectedFinding],
      findings: ReviewFinding*
  ): List[FindingId] =
    IdentifiedFinding
      .identify(
        round = 2,
        open = open,
        rejected = rejected,
        keyed = KeyedFinding.forAgent(0, findings.toList)
      )
      .map(_.id)

  test("a re-reported rejection does not take a same-title entry's id"):
    // The rejection was at line 20; the open follow-up with its title is at
    // line 80 of the same file.
    val at20 = Some(Location("A.scala", Some(20)))
    assertEquals(
      idsWithRejected(
        List(
          OpenFinding(
            FindingId("R1.I1.2"),
            Title("leaks a handle"),
            OpenReason.OutOfScope("later"),
            Some(Location("A.scala", Some(80)))
          )
        ),
        List(RejectedFinding(Title("leaks a handle"), at20, "a false alarm")),
        finding("leaks a handle").copy(location = at20)
      ),
      List(FindingId("R2.I1.1"))
    )

  test("a finding naming an open id takes it, whatever its title"):
    assertEquals(
      idsOf(
        List(open("R1.I1.1", "leaks a handle", "A.scala")),
        reported("stream left open", "B.scala", reopens = Some("R1.I1.1"))
      ),
      List(FindingId("R1.I1.1"))
    )

  test("a finding naming an id that is not open falls back to its title"):
    assertEquals(
      idsOf(
        List(open("R1.I1.1", "leaks a handle", "A.scala")),
        reported("leaks a handle", "A.scala", reopens = Some("R9.I9.9"))
      ),
      List(FindingId("R1.I1.1"))
    )

  test("the same title in another file is a new finding"):
    assertEquals(
      idsOf(
        List(open("R1.I1.1", "missing test", "A.scala")),
        reported("missing test", "B.scala")
      ),
      List(FindingId("R2.I1.1"))
    )

  test("one round's findings sharing title and location share an id"):
    assertEquals(
      idsOf(
        Nil,
        reported("missing test", "A.scala"),
        reported("missing test", "B.scala"),
        reported("missing test", "A.scala")
      ),
      List(FindingId("R2.I1.1"), FindingId("R2.I1.2"), FindingId("R2.I1.1"))
    )

  test("a title matching two open entries in one file is a new finding"):
    assertEquals(
      idsOf(
        List(
          open("R1.I1.1", "missing test", "A.scala"),
          open("R1.I1.2", "missing test", "A.scala")
        ),
        reported("missing test", "A.scala")
      ),
      List(FindingId("R2.I1.1"))
    )

  test("an entry two different findings match by title reopens neither"):
    // Which of them the entry was cannot be told, so both are new.
    val lines = List(10, 50).map: line =>
      finding("missing null check")
        .copy(location = Some(Location("Foo.scala", Some(line))))
    assertEquals(
      idsOf(List(open("R1.I1.1", "missing null check", "Foo.scala")), lines*),
      List(FindingId("R2.I1.1"), FindingId("R2.I1.2"))
    )

  test("a copy of a defect without `reopens` shares the id another names"):
    assertEquals(
      idsOf(
        List(open("R1.I1.1", "leaks a handle", "A.scala")),
        reported("stream left open", "A.scala"),
        reported("stream left open", "A.scala", reopens = Some("R1.I1.1"))
      ),
      List(FindingId("R1.I1.1"), FindingId("R1.I1.1"))
    )

  test(
    "an entry one finding names and another matches by title goes to the namer"
  ):
    // The reworded finding names the entry, so the other one with its old
    // title elsewhere in the file is a different defect.
    assertEquals(
      idsOf(
        List(open("R1.I1.1", "missing null check", "Foo.scala")),
        reported("null deref in parse", "Foo.scala", reopens = Some("R1.I1.1")),
        finding("missing null check")
          .copy(location = Some(Location("Foo.scala", Some(50))))
      ),
      List(FindingId("R1.I1.1"), FindingId("R2.I1.2"))
    )
