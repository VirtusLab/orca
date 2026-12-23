package orca.review

/** [[FixOutcome.reconcile]]'s rules, exercised directly: the loops only ever
  * see the reconciled result.
  */
class FixOutcomeReconcileTest extends munit.FunSuite:

  private val F1 = FindingId("F1")
  private val F2 = FindingId("F2")

  private val handed: List[IdentifiedFinding] =
    reported(List(finding("leaks a handle"), finding("null check missing")))

  private def reconciled(
      fixed: List[FindingId] = Nil,
      declined: List[RefusedFinding] = Nil,
      notAProblem: List[RefusedFinding] = Nil
  ): ReconciledFixOutcome =
    FixOutcome.reconcile(handed, FixOutcome(fixed, declined, notAProblem))

  test("each verdict lands on the finding it names, with its reason"):
    val outcome = reconciled(
      fixed = List(F2),
      declined = List(RefusedFinding(F1, "by design"))
    )
    assertEquals(
      (outcome.fixed, outcome.declined.map(f => (f.id, f.reason))),
      (List(F2), List((F1, OpenReason.Declined("by design"))))
    )

  test("a finding the reply leaves out is unaccounted"):
    assertEquals(
      reconciled(fixed = List(F1)).unaccounted.map(_.id),
      List(F2)
    )

  test("an id that was not handed out is reported as unknown"):
    val ghost = FindingId("F9")
    assertEquals(
      reconciled(
        fixed = List(F1),
        notAProblem = List(RefusedFinding(ghost, "no"))
      ).unknownIds,
      List(ghost)
    )

  test("a finding named fixed twice is one fixed entry"):
    assertEquals(reconciled(fixed = List(F1, F1)).fixed, List(F1))

  test("a finding under every verdict counts as fixed only"):
    val refusal = List(RefusedFinding(F1, "a reason"))
    val outcome =
      reconciled(fixed = List(F1), declined = refusal, notAProblem = refusal)
    assertEquals(
      (outcome.fixed, outcome.declined, outcome.notAProblem),
      (List(F1), Nil, Nil)
    )

  test("a finding both declined and not a problem counts as declined only"):
    val refusal = List(RefusedFinding(F1, "a reason"))
    val outcome = reconciled(declined = refusal, notAProblem = refusal)
    assertEquals(
      (outcome.declined.map(_.id), outcome.notAProblem),
      (List(F1), Nil)
    )
