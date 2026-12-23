package orca.review

import orca.runlog.FindingCounter

/** What a review has recorded so far, which a new report may repeat. An id is
  * in at most one list, once; a new entry for it replaces the old one in place.
  */
private[review] case class RecordedFindings(
    open: List[OpenFinding],
    notAProblem: List[RejectedFinding]
):
  def contains(id: FindingId): Boolean =
    open.exists(_.id == id) || notAProblem.exists(_.id == id)

  /** This without the open findings of `gates`, which are about to run and
    * report afresh. `notAProblem` never holds a gate's finding.
    */
  def withoutGates(gates: Set[GateSource]): RecordedFindings =
    copy(open = open.filterNot(_.gate.exists(gates)))

  /** This updated by each decision's verdict.
    *
    * A gate's finding the fixer judged not a problem stays open: only the gate
    * can clear it. A finding wrongly claimed fixed leaves the record unless it
    * is reported again.
    */
  def settle(decisions: List[Decision]): RecordedFindings =
    decisions.foldLeft(this)(_.settled(_))

  /** This with each of `findings` open for `reason`. */
  def leaveOpen(
      findings: List[IdentifiedFinding],
      reason: OpenReason
  ): RecordedFindings =
    findings.foldLeft(this)((recorded, f) => recorded.withOpen(f.open(reason)))

  private def settled(decision: Decision): RecordedFindings =
    val finding = decision.finding
    decision.verdict match
      case Verdict.Fixed =>
        RecordedFindings(
          open = open.filterNot(_.id == finding.id),
          notAProblem = notAProblem.filterNot(_.id == finding.id)
        )
      case Verdict.Declined(reason) =>
        withOpen(finding.open(OpenReason.Declined(reason)))
      case Verdict.NotAProblem(reason) if finding.gate.isDefined =>
        withOpen(finding.open(OpenReason.NotAProblemButFailing(reason)))
      case Verdict.NotAProblem(reason) =>
        withRejected(finding.rejected(reason))
      case Verdict.FollowUp(reason) =>
        withOpen(finding.open(OpenReason.OutOfScope(reason)))
      case Verdict.Unanswered =>
        withOpen(finding.open(OpenReason.Unaccounted))

  private def withOpen(entry: OpenFinding): RecordedFindings =
    RecordedFindings(
      open = RecordedFindings.put(open, entry)(_.id),
      notAProblem = notAProblem.filterNot(_.id == entry.id)
    )

  private def withRejected(entry: RejectedFinding): RecordedFindings =
    RecordedFindings(
      open = open.filterNot(_.id == entry.id),
      notAProblem = RecordedFindings.put(notAProblem, entry)(_.id)
    )

private[review] object RecordedFindings:
  val empty: RecordedFindings = RecordedFindings(Nil, Nil)

  /** What earlier reviews recorded, as what a review starts from.
    *
    * A check failing in two of them left the same title and location open twice
    * under one gate: that is one entry, under its first id, its records folded
    * in order ([[refreshedEntry]]). An unnumbered id ([[OpenFinding.custom]])
    * is too long for a reviewer to copy, so that entry gets a number, as does
    * any whose id an entry before it has.
    */
  def seeds(
      counter: FindingCounter,
      prior: List[ReviewOutcome]
  ): RecordedFindings =
    val open = prior.flatMap(_.openFindings)
    val rejected = prior.flatMap(_.notAProblem).distinct
    // A lost event log restarts the count, and a new finding under a recorded
    // entry's id would replace that entry.
    counter.skipTo(
      (open.map(_.id) ++ rejected.map(_.id))
        .flatMap(_.number)
        .maxOption
        .getOrElse(0)
    )
    def key(f: OpenFinding): (Defect, Option[GateSource]) = (f.defect, f.gate)
    val byKey = open.groupBy(key)
    val merged = open
      .map(key)
      .distinct
      .map: k =>
        val records = byKey(k)
        records
          .reduceLeft((earlier, latest) =>
            refreshedEntry(earlier = earlier, latest = latest)
          )
          .copy(id = records.head.id)
    val ids = distinctIds(counter, merged.map(_.id) ++ rejected.map(_.id))
    val (openIds, rejectedIds) = ids.splitAt(merged.size)
    RecordedFindings(
      open = merged.zip(openIds).map((f, id) => f.copy(id = id)),
      notAProblem = rejected.zip(rejectedIds).map((f, id) => f.copy(id = id))
    )

  /** `ids` in order, with a new one for each that is unnumbered or repeats one
    * before it.
    */
  private def distinctIds(
      counter: FindingCounter,
      ids: List[FindingId]
  ): List[FindingId] =
    ids.foldLeft(List.empty[FindingId]): (kept, id) =>
      val keeps = id.number.isDefined && !kept.contains(id)
      kept :+ (if keeps then id else FindingId.next(counter))

  /** `earlier` updated by `latest`, a later record of the same finding:
    * `latest`, except that a follow-up ([[OpenReason.OutOfScope]]) keeps its
    * reason, as it is final.
    */
  private def refreshedEntry(
      earlier: OpenFinding,
      latest: OpenFinding
  ): OpenFinding =
    if earlier.reason.isFollowUp then latest.copy(reason = earlier.reason)
    else latest

  /** `entries` with `entry` in place of the one with its id, or else at the
    * end.
    */
  private def put[A](entries: List[A], entry: A)(
      idOf: A => FindingId
  ): List[A] =
    if entries.exists(e => idOf(e) == idOf(entry)) then
      entries.map(e => if idOf(e) == idOf(entry) then entry else e)
    else entries :+ entry
