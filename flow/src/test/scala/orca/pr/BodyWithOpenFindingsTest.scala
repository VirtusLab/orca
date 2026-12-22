package orca.pr

import munit.FunSuite
import orca.plan.Title
import orca.review.{
  FindingId,
  FollowUpTicket,
  FollowUpTickets,
  SettledFollowUp,
  Location,
  OpenFinding,
  OpenFindings,
  OpenReason,
  RejectedFinding,
  SkippedReview
}

/** The section's own text. That a PR body carries it at all is
  * [[OpenPrFromBranchTest]] and [[OpenPrIfGitHubTest]].
  */
class BodyWithOpenFindingsTest extends FunSuite:

  test("each open finding is one bullet with its title and reason"):
    val open = OpenFindings(
      List(
        OpenFinding(
          FindingId("R1.I1.1"),
          Title("Null check missing"),
          OpenReason.CapReached(5),
          None
        ),
        OpenFinding(
          FindingId("R1.I1.2"),
          Title("Rename foo"),
          OpenReason.NoFixes,
          None
        )
      ),
      skipped = None,
      notAProblem = Nil
    )
    val rendered =
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open))
    assert(rendered.startsWith("Body\n\n## Open review findings\n"), rendered)
    // The lead has to own up to the fixer's declines: the loop returns them in
    // the same list as what stayed open at the cap.
    assert(rendered.contains("including findings the fixer declined"), rendered)
    assertEquals(
      rendered.linesIterator.filter(_.startsWith("- ")).toList,
      List(
        s"- Null check missing — ${OpenReason.CapReached(5).describe}",
        s"- Rename foo — ${OpenReason.NoFixes.describe}"
      )
    )

  test("a bullet names where the finding points when the reviewer said"):
    // The reviewer that first reported it named the place, and an entry seeded
    // from an earlier loop still carries it — so the PR body can point a reader
    // at the code.
    val open = OpenFindings(
      List(
        OpenFinding(
          FindingId("R1.I1.1"),
          Title("Null check missing"),
          OpenReason.NoFixes,
          Some(Location("src/main/Foo.scala", Some(42)))
        )
      ),
      skipped = None,
      notAProblem = Nil
    )
    val rendered =
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open))
    assert(
      rendered.endsWith(
        s"- Null check missing (`src/main/Foo.scala:42`) — " +
          OpenReason.NoFixes.describe
      ),
      rendered
    )

  test("a multi-line title and reason are collapsed onto one bullet"):
    val open = OpenFindings(
      List(
        OpenFinding(
          FindingId("R1.I1.1"),
          Title("Rename\n  foo"),
          OpenReason.OutOfScope("out of\n  scope:\nsee plan"),
          None
        )
      ),
      skipped = None,
      notAProblem = Nil
    )
    val rendered =
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open))
    assert(rendered.endsWith("- Rename foo — out of scope: see plan"), rendered)

  test("a skipped review is said, so the PR does not read as reviewed clean"):
    val open = OpenFindings(
      Nil,
      skipped = Some(SkippedReview.NoStartingCommit),
      notAProblem = Nil
    )
    assertEquals(
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open)),
      "Body\n\n## Open review findings\n\n" +
        s"The review did not run: ${SkippedReview.NoStartingCommit.describe}."
    )

  private val followUp = OpenFinding(
    FindingId("R1.I1.1"),
    Title("Cache the parser"),
    OpenReason.OutOfScope("the request is about the CLI flags"),
    None
  )

  test("an out-of-scope finding is listed only under the Follow-ups heading"):
    val inScope = OpenFinding(
      FindingId("R1.I1.2"),
      Title("Null check missing"),
      OpenReason.NoFixes,
      None
    )
    val open = OpenFindings(
      List(followUp, inScope),
      skipped = None,
      notAProblem = Nil
    )
    val rendered =
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open))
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
    val open = OpenFindings(List(followUp), skipped = None, notAProblem = Nil)
    val rendered =
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open))
    assert(rendered.startsWith("Body\n\n## Follow-ups\n"), rendered)
    assert(!rendered.contains("## Open review findings"), rendered)

  test("a not-a-problem finding leaves the body unchanged"):
    val open = OpenFindings(
      Nil,
      skipped = None,
      notAProblem = List(
        RejectedFinding(Title("Rename foo"), None, "foo is the public name")
      )
    )
    assertEquals(
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open)),
      "Body"
    )

  test("a not-a-problem finding stays out of a rendered section"):
    val open = OpenFindings(
      List(followUp),
      skipped = None,
      notAProblem = List(
        RejectedFinding(Title("Rename foo"), None, "foo is the public name")
      )
    )
    val rendered =
      bodyWithOpenFindings("Body", open, FollowUpTickets.oneEach(open))
    assert(rendered.contains("Cache the parser"), rendered)
    assert(!rendered.contains("Rename foo"), rendered)
    assert(!rendered.contains("foo is the public name"), rendered)

  test("follow-ups are listed as tickets, then the settled ones on one line"):
    val reuse = OpenFinding(
      FindingId("R1.I1.2"),
      Title("Reuse the parsed config"),
      OpenReason.OutOfScope("not asked for"),
      Some(Location("src/Config.scala", Some(7)))
    )
    val settled = followUp.copy(id = FindingId("S1"), title = Title("Old"))
    val open = OpenFindings(
      List(followUp, reuse, settled),
      skipped = None,
      notAProblem = Nil
    )
    val tickets = FollowUpTickets(
      List(
        FollowUpTicket(
          Title("Parse the config once"),
          "Cache and reuse it.",
          List(followUp, reuse)
        )
      ),
      settled = List(SettledFollowUp(settled, "task 2 removed it"))
    )
    assertEquals(
      bodyWithOpenFindings("Body", open, tickets),
      "Body\n\n## Follow-ups\n\nReview findings put in the backlog " +
        "instead of being fixed in this change, as tickets:\n\n" +
        "- Parse the config once (`src/Config.scala:7`) — Cache and reuse " +
        "it.\n\nSettled by the final code: Old (task 2 removed it)."
    )
