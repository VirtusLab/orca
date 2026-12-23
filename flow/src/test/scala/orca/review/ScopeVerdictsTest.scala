package orca.review

import orca.plan.Title

class ScopeVerdictsTest extends munit.FunSuite:
  private val asked: List[IdentifiedFinding] =
    reported(List(finding("cache"), finding("retry")))

  private def ruling(id: String, reason: String): ScopeRuling =
    ScopeRuling(FindingId(id), reason)

  test("a finding ruled both ways is fixed now, not a follow-up"):
    val verdicts = ScopeVerdicts.resolve(
      asked.take(1),
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("F1", "not asked for")),
        fixNow = List(ruling("F1", "the request needs it")),
        drop = Nil
      )
    )
    assertEquals(
      (verdicts.followUps, verdicts.fixNow),
      (Nil, Set(FindingId("F1")))
    )

  test("a finding the arbiter gives no ruling on is fixed now"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("F1", "not asked for")),
        fixNow = Nil,
        drop = Nil
      )
    )
    assertEquals(
      (verdicts.fixNow, verdicts.unruled),
      (Set(FindingId("F2")), List("retry"))
    )

  test("a finding ruled a follow-up is open with the arbiter's reason"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("F1", "not asked for")),
        fixNow = List(ruling("F2", "asked for")),
        drop = Nil
      )
    )
    assertEquals(
      verdicts.followUps.map(f => (f.id, f.reason)),
      List((FindingId("F1"), OpenReason.OutOfScope("not asked for")))
    )

  test("the summary names a finding with no ruling and an unknown id"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = List(
          ruling("F1", "not asked for"),
          ruling("F9", "no idea")
        ),
        fixNow = Nil,
        drop = Nil
      )
    )
    assertEquals(
      verdicts.summary,
      "Scope arbiter: 1 to fix now, 1 follow-ups, 0 not a problem; " +
        "gave no ruling on retry; named F9, which it was not asked about"
    )

  test("a finding ruled dropped is rejected with the reason"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        project = "a project",
        followUp = Nil,
        fixNow = List(ruling("F2", "asked for")),
        drop = List(ruling("F1", "duplicate of retry"))
      )
    )
    assertEquals(
      (verdicts.dropped, verdicts.fixNow),
      (
        List(
          RejectedFinding(
            FindingId("F1"),
            Title("cache"),
            None,
            "duplicate of retry"
          )
        ),
        Set(FindingId("F2"))
      )
    )

  test("a finding ruled a follow-up and dropped is a follow-up"):
    val verdicts = ScopeVerdicts.resolve(
      asked.take(1),
      ScopeRulings(
        project = "a project",
        followUp = List(ruling("F1", "not asked for")),
        fixNow = Nil,
        drop = List(ruling("F1", "not worth a follow-up"))
      )
    )
    assertEquals(
      (verdicts.followUps.map(_.id), verdicts.dropped),
      (List(FindingId("F1")), Nil)
    )
