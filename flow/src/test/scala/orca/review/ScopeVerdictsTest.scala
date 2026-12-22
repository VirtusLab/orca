package orca.review

import orca.plan.Title

class ScopeVerdictsTest extends munit.FunSuite:
  private val asked: List[IdentifiedFinding] =
    KeyedFinding
      .forAgent(
        testRound(1),
        0,
        FindingOrigin.Reviewer,
        List(finding("cache"), finding("retry"))
      )
      .map(k => IdentifiedFinding(FindingId(k.key), k))

  private def ruling(title: String, reason: String): ScopeRuling =
    ScopeRuling(Title(title), reason)

  test("a finding ruled both ways is fixed now, not a follow-up"):
    val verdicts = ScopeVerdicts.resolve(
      asked.take(1),
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("abc12345.R1.I1.1 cache", "not asked for")),
        fixNow = List(ruling("abc12345.R1.I1.1 cache", "the request needs it")),
        drop = Nil
      )
    )
    assertEquals(
      (verdicts.followUps, verdicts.fixNow),
      (Nil, Set(FindingId("abc12345.R1.I1.1")))
    )

  test("a finding the arbiter gives no ruling on is fixed now"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("abc12345.R1.I1.1 cache", "not asked for")),
        fixNow = Nil,
        drop = Nil
      )
    )
    assertEquals(
      (verdicts.fixNow, verdicts.unruled),
      (Set(FindingId("abc12345.R1.I1.2")), List("retry"))
    )

  test("a finding ruled a follow-up is open with the arbiter's reason"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("abc12345.R1.I1.1 cache", "not asked for")),
        fixNow = List(ruling("abc12345.R1.I1.2 retry", "asked for")),
        drop = Nil
      )
    )
    assertEquals(
      verdicts.followUps.map(f => (f.id, f.reason)),
      List(
        (FindingId("abc12345.R1.I1.1"), OpenReason.OutOfScope("not asked for"))
      )
    )

  test("the summary names a finding with no ruling and an unmatched ruling"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = List(
          ruling("abc12345.R1.I1.1 cache", "not asked for"),
          ruling("abc12345.R1.I9.9 ghost", "no idea")
        ),
        fixNow = Nil,
        drop = Nil
      )
    )
    assertEquals(
      verdicts.summary,
      "Scope arbiter: 1 to fix now, 1 follow-ups, 0 not a problem; " +
        "gave no ruling on retry; named abc12345.R1.I9.9 ghost, which matched no " +
        "finding it was asked about"
    )

  test("a finding ruled dropped is rejected with the reason"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = Nil,
        fixNow = List(ruling("abc12345.R1.I1.2 retry", "asked for")),
        drop = List(ruling("abc12345.R1.I1.1 cache", "duplicate of retry"))
      )
    )
    assertEquals(
      (verdicts.dropped, verdicts.fixNow),
      (
        List(
          RejectedFinding(
            Title("cache"),
            None,
            "duplicate of retry"
          )
        ),
        Set(FindingId("abc12345.R1.I1.2"))
      )
    )

  test("a finding ruled a follow-up and dropped is a follow-up"):
    val verdicts = ScopeVerdicts.resolve(
      asked.take(1),
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("abc12345.R1.I1.1 cache", "not asked for")),
        fixNow = Nil,
        drop = List(ruling("abc12345.R1.I1.1 cache", "not worth a follow-up"))
      )
    )
    assertEquals(
      (verdicts.followUps.map(_.id), verdicts.dropped),
      (List(FindingId("abc12345.R1.I1.1")), Nil)
    )
