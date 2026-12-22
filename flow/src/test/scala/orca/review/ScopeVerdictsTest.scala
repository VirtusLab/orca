package orca.review

import orca.plan.Title

class ScopeVerdictsTest extends munit.FunSuite:
  private val asked: List[OutOfScopeProposal] =
    KeyedFinding
      .forAgent(
        0,
        FindingOrigin.Reviewer,
        List(finding("cache"), finding("retry"))
      )
      .map(k =>
        OutOfScopeProposal(
          IdentifiedFinding(FindingId(s"R1.${k.key}"), k),
          "later"
        )
      )

  private def ruling(title: String, reason: String): ScopeRuling =
    ScopeRuling(Title(title), reason)

  test("a finding ruled both ways is sent back, not a follow-up"):
    val verdicts = ScopeVerdicts.resolve(
      asked.take(1),
      ScopeRulings(
        outOfScope = List(ruling("I1.1 cache", "not asked for")),
        inScope = List(ruling("I1.1 cache", "the request needs it"))
      )
    )
    assertEquals(
      (verdicts.followUps, verdicts.sentBack.map(s => (s.finding.id, s.why))),
      (
        Nil,
        List(
          (
            FindingId("R1.I1.1"),
            SentBackReason.RuledInScope("the request needs it")
          )
        )
      )
    )

  test("a proposal the arbiter gives no ruling on is sent back as unruled"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        outOfScope = List(ruling("I1.1 cache", "not asked for")),
        inScope = Nil
      )
    )
    assertEquals(
      verdicts.sentBack.map(s => (s.finding.id, s.why)),
      List((FindingId("R1.I1.2"), SentBackReason.NoRuling))
    )

  test("the summary names a finding with no ruling and an unmatched ruling"):
    val verdicts = ScopeVerdicts.resolve(
      asked,
      ScopeRulings(
        outOfScope = List(
          ruling("I1.1 cache", "not asked for"),
          ruling("I9.9 ghost", "no idea")
        ),
        inScope = Nil
      )
    )
    assertEquals(
      verdicts.summary,
      "Scope arbiter: 1 kept out of scope, 1 sent back to the fixer; " +
        "gave no ruling on retry; named I9.9 ghost, which matched no " +
        "finding it was asked about"
    )
