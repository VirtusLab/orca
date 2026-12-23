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

  test("a finding naming a rejected id takes it"):
    val recorded =
      RecordedFindings(
        Nil,
        List(
          RejectedFinding(
            FindingId("F1"),
            Title("leaks a handle"),
            None,
            "a false alarm"
          )
        )
      )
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
