package orca.review

import orca.plan.Title

class ReviewFormattingTest extends munit.FunSuite:

  test("formatFinding renders the key, title, location, and suggestion"):
    val real = ReviewFinding(
      title = Title("Unbounded growth in `processBatch`"),
      description = "Unbounded growth in `processBatch`",
      location = Some(Location("src/main/Foo.scala", Some(42))),
      suggestion = Some("stream batches instead of buffering"),
      reopens = None
    )
    val rendered = formatFinding("I1.1", real)
    assert(
      rendered.startsWith("- I1.1 Unbounded growth in `processBatch`"),
      rendered
    )
    assert(
      rendered.contains("at src/main/Foo.scala:42"),
      s"missing location: $rendered"
    )
    assert(
      rendered.contains("suggestion: stream batches"),
      s"missing suggestion: $rendered"
    )

  test("formatReviewerOutcome bullets carry the agent's own key index"):
    // Keys name the agent that reported the finding, so the second agent's
    // findings are I2.n — that is what the fixer echoes back.
    val rendered = formatReviewerOutcome(
      "second",
      KeyedFinding.forAgent(1, List(finding("x"), finding("y")))
    )
    assert(rendered.contains("- I2.1 x"), rendered)
    assert(rendered.contains("- I2.2 y"), rendered)

  test("formatFinding renders a file-only location with no trailing line"):
    // A line without a file is unrepresentable (Location pairs them); this
    // pins the still-valid file-without-line case.
    val fileOnly = ReviewFinding(
      title = Title("Nit"),
      description = "Nit",
      location = Some(Location("src/main/Foo.scala", None)),
      suggestion = None,
      reopens = None
    )
    val rendered = formatFinding("I1.1", fileOnly)
    assert(
      rendered.contains("at src/main/Foo.scala") &&
        !rendered.contains("src/main/Foo.scala:"),
      s"expected a file-only location with no line; got: $rendered"
    )

  test("formatOpenFindings splits open, follow-ups and not-a-problem"):
    val rendered = formatOpenFindings(
      open = List(
        OpenFinding(
          FindingId("R1.I1.1"),
          Title("Cache the parser"),
          OpenReason.OutOfScope("not part of the request"),
          None
        ),
        OpenFinding(
          FindingId("R1.I1.2"),
          Title("Null check missing"),
          OpenReason.NoFixes,
          Some(Location("src/main/Foo.scala", Some(42)))
        )
      ),
      notAProblem = List(
        RejectedFinding(
          Title("Rename foo"),
          Some(Location("src/main/Bar.scala", Some(7))),
          "foo is the public name"
        )
      )
    )
    assertEquals(
      rendered,
      Some(
        s"""Findings still open (1):
           |  - Null check missing
           |    at src/main/Foo.scala:42
           |    ${OpenReason.NoFixes.describe}
           |Follow-ups (1):
           |  - Cache the parser
           |    not part of the request
           |Rejected as not a problem (1):
           |  - Rename foo
           |    at src/main/Bar.scala:7
           |    foo is the public name""".stripMargin
      )
    )

  test("formatOpenFindings prints a rejection-only exit"):
    val rendered = formatOpenFindings(
      open = Nil,
      notAProblem = List(
        RejectedFinding(Title("Rename foo"), None, "foo is the public name")
      )
    )
    assertEquals(
      rendered,
      Some(
        """Rejected as not a problem (1):
          |  - Rename foo
          |    foo is the public name""".stripMargin
      )
    )

  test("formatOpenFindings has no block for an empty exit"):
    assertEquals(formatOpenFindings(open = Nil, notAProblem = Nil), None)
