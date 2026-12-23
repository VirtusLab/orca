package orca.pr

import munit.FunSuite
import orca.plan.Title
import orca.review.{
  FindingId,
  Location,
  OpenFinding,
  ReviewOutcome,
  OpenReason,
  RejectedFinding,
  SkippedReview
}

/** The section's own text. That a PR body carries it at all is
  * [[OpenPrFromBranchTest]] and [[OpenPrIfGitHubTest]].
  */
class BodyWithOpenFindingsTest extends FunSuite:

  test("each open finding is one bullet with its title and reason"):
    val review = ReviewOutcome(
      List(
        OpenFinding(
          FindingId("F1"),
          Title("Null check missing"),
          OpenReason.CapReached(5),
          None,
          gate = None
        ),
        OpenFinding(
          FindingId("F2"),
          Title("Rename foo"),
          OpenReason.Unaccounted,
          None,
          gate = None
        )
      ),
      skipped = None,
      notAProblem = Nil
    )
    val rendered = bodyWithOpenFindings("Body", review)
    assert(rendered.startsWith("Body\n\n## Open review findings\n"), rendered)
    // The lead has to own up to the fixer's declines: the loop returns them in
    // the same list as what stayed open at the cap.
    assert(rendered.contains("including findings the fixer declined"), rendered)
    assertEquals(
      rendered.linesIterator.filter(_.startsWith("- ")).toList,
      List(
        s"- Null check missing — ${OpenReason.CapReached(5).describe}",
        s"- Rename foo — ${OpenReason.Unaccounted.describe}"
      )
    )

  test("a bullet names where the finding points when the reviewer said"):
    // The reviewer that first reported it named the place, and an entry seeded
    // from an earlier loop still carries it — so the PR body can point a reader
    // at the code.
    val review = ReviewOutcome(
      List(
        OpenFinding(
          FindingId("F1"),
          Title("Null check missing"),
          OpenReason.Unaccounted,
          Some(Location("src/main/Foo.scala", Some(42))),
          gate = None
        )
      ),
      skipped = None,
      notAProblem = Nil
    )
    val rendered = bodyWithOpenFindings("Body", review)
    assert(
      rendered.endsWith(
        s"- Null check missing (`src/main/Foo.scala:42`) — " +
          OpenReason.Unaccounted.describe
      ),
      rendered
    )

  test("a multi-line title and reason are collapsed onto one bullet"):
    val review = ReviewOutcome(
      List(
        OpenFinding(
          FindingId("F1"),
          Title("Rename\n  foo"),
          OpenReason.OutOfScope("out of\n  scope:\nsee plan"),
          None,
          gate = None
        )
      ),
      skipped = None,
      notAProblem = Nil
    )
    val rendered = bodyWithOpenFindings("Body", review)
    assert(rendered.endsWith("- Rename foo — out of scope: see plan"), rendered)

  test("a skipped review is said, so the PR does not read as reviewed clean"):
    val review = ReviewOutcome(
      Nil,
      skipped = Some(SkippedReview.NoStartingCommit),
      notAProblem = Nil
    )
    assertEquals(
      bodyWithOpenFindings("Body", review),
      "Body\n\n## Open review findings\n\n" +
        s"The review did not run: ${SkippedReview.NoStartingCommit.describe}."
    )

  private val followUp = OpenFinding(
    FindingId("F1"),
    Title("Cache the parser"),
    OpenReason.OutOfScope("the request is about the CLI flags"),
    None,
    gate = None
  )

  test("an out-of-scope finding is listed only under the Follow-ups heading"):
    val inScope = OpenFinding(
      FindingId("F2"),
      Title("Null check missing"),
      OpenReason.Unaccounted,
      None,
      gate = None
    )
    val review = ReviewOutcome(
      List(followUp, inScope),
      skipped = None,
      notAProblem = Nil
    )
    val rendered = bodyWithOpenFindings("Body", review)
    val (openPart, followUpPart) =
      rendered.splitAt(rendered.indexOf("## Follow-ups"))
    assert(!openPart.contains("Cache the parser"), rendered)
    assert(openPart.contains("Null check missing"), rendered)
    assert(!followUpPart.contains("Null check missing"), rendered)
    assert(
      followUpPart.endsWith(
        "- Cache the parser — the request is about the CLI flags"
      ),
      rendered
    )

  test("only follow-ups leaves out the Open review findings section"):
    val review =
      ReviewOutcome(List(followUp), skipped = None, notAProblem = Nil)
    val rendered = bodyWithOpenFindings("Body", review)
    assert(rendered.startsWith("Body\n\n## Follow-ups\n"), rendered)
    assert(!rendered.contains("## Open review findings"), rendered)

  test("a not-a-problem finding leaves the body unchanged"):
    val review = ReviewOutcome(
      Nil,
      skipped = None,
      notAProblem = List(
        RejectedFinding(
          FindingId("F1"),
          Title("Rename foo"),
          None,
          "foo is the public name"
        )
      )
    )
    assertEquals(bodyWithOpenFindings("Body", review), "Body")

  test("a not-a-problem finding stays out of a rendered section"):
    val review = ReviewOutcome(
      List(followUp),
      skipped = None,
      notAProblem = List(
        RejectedFinding(
          FindingId("F1"),
          Title("Rename foo"),
          None,
          "foo is the public name"
        )
      )
    )
    val rendered = bodyWithOpenFindings("Body", review)
    assert(rendered.contains("Cache the parser"), rendered)
    assert(!rendered.contains("Rename foo"), rendered)
    assert(!rendered.contains("foo is the public name"), rendered)
