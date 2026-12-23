package orca.review

/** [[FixOutcome.decide]]'s rules, exercised directly: the loop only ever sees
  * the decisions.
  */
class FixOutcomeReconcileTest extends munit.FunSuite:

  private val F1 = FindingId("F1")
  private val F2 = FindingId("F2")

  private val handed: List[IdentifiedFinding] =
    reported(List(finding("leaks a handle"), finding("null check missing")))

  /** The verdict on each handed finding, and the unknown ids. */
  private def decided(
      fixed: List[FindingId] = Nil,
      declined: List[RefusedFinding] = Nil,
      notAProblem: List[RefusedFinding] = Nil
  ): (Map[FindingId, Verdict], List[FindingId]) =
    val (decisions, unknownIds) =
      FixOutcome.decide(handed, FixOutcome(fixed, declined, notAProblem))
    assertEquals(decisions.size, handed.size)
    (decisions.map(d => d.finding.id -> d.verdict).toMap, unknownIds)

  test("each verdict lands on the finding it names, with its reason"):
    val (verdicts, _) = decided(
      declined = List(RefusedFinding(F2, "by design")),
      notAProblem = List(RefusedFinding(F1, "a false alarm"))
    )
    assertEquals(
      verdicts,
      Map(
        F1 -> Verdict.NotAProblem("a false alarm"),
        F2 -> Verdict.Declined("by design")
      )
    )

  test("a finding the reply leaves out is unanswered"):
    val (verdicts, _) = decided(fixed = List(F1))
    assertEquals(verdicts(F2), Verdict.Unanswered)

  test("an id that was not handed out is reported as unknown"):
    val ghost = FindingId("F9")
    val (_, unknownIds) = decided(
      fixed = List(F1),
      notAProblem = List(RefusedFinding(ghost, "no"))
    )
    assertEquals(unknownIds, List(ghost))

  test("a finding named fixed twice gets one decision"):
    val (verdicts, _) = decided(fixed = List(F1, F1))
    assertEquals(verdicts(F1), Verdict.Fixed)

  test("a finding under every verdict counts as fixed"):
    val refusal = List(RefusedFinding(F1, "a reason"))
    val (verdicts, _) =
      decided(fixed = List(F1), declined = refusal, notAProblem = refusal)
    assertEquals(verdicts(F1), Verdict.Fixed)

  test("a finding both declined and not a problem counts as declined"):
    val refusal = List(RefusedFinding(F1, "a reason"))
    val (verdicts, _) = decided(declined = refusal, notAProblem = refusal)
    assertEquals(verdicts(F1), Verdict.Declined("a reason"))
