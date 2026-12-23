package orca.review

import orca.json.{JsonData, given}
import orca.runlog.FindingCounter

/** A reported finding with its [[FindingId]], which the screen, the scope
  * arbiter and the fixer name it by. `gate` is the gate that reported it,
  * `None` for a reviewer's.
  */
private[review] case class IdentifiedFinding(
    id: FindingId,
    gate: Option[GateSource],
    finding: ReviewFinding
) derives JsonData:
  /** This finding recorded as still open, for `reason`. */
  def open(reason: OpenReason): OpenFinding =
    OpenFinding(id, finding.title, reason, finding.location, gate)

  /** This finding rejected as not a problem, for `reason`. */
  def rejected(reason: String): RejectedFinding =
    RejectedFinding(id, finding.title, finding.location, reason)

/** What a review has recorded so far, which a new report may repeat. */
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

private[review] object RecordedFindings:
  val empty: RecordedFindings = RecordedFindings(Nil, Nil)

private[review] object IdentifiedFinding:
  /** What one agent or check reported (`gate` as on [[IdentifiedFinding]]). A
    * reviewer's finding gets the id of the entry of `recorded` its `reopens`
    * names, or else a new one; a gate's always gets a new one. Doesn't wait for
    * the rest of the round, so an agent's findings can be shown as soon as it
    * finishes.
    */
  def reported(
      counter: FindingCounter,
      gate: Option[GateSource],
      recorded: RecordedFindings,
      findings: List[ReviewFinding]
  ): List[IdentifiedFinding] =
    findings.map: f =>
      // The lint summariser's reply has the field too, though a gate isn't
      // shown any ids. Under a reviewer's id, its finding would replace the
      // reviewer's.
      val reopened =
        if gate.isDefined then None else f.reopens.filter(recorded.contains)
      IdentifiedFinding(reopened.getOrElse(FindingId.next(counter)), gate, f)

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

  /** `findings` as one entry per id: two reviewers can report one recorded
    * finding again in the same round. The first copy leads, with what the
    * others say added to its description.
    */
  def mergeById(findings: List[IdentifiedFinding]): List[IdentifiedFinding] =
    val byId = findings.groupBy(_.id)
    findings.map(_.id).distinct.map(id => merged(byId(id)))

  private def merged(copies: List[IdentifiedFinding]): IdentifiedFinding =
    val lead = copies.head
    val details = copies.tail.map(c => detail(c.finding))
    lead.copy(finding =
      lead.finding.copy(description =
        (lead.finding.description :: details)
          .filter(_.nonEmpty)
          .mkString("\n\n")
      )
    )

  private def detail(finding: ReviewFinding): String =
    // Exhaustive destructure: a new `ReviewFinding` field stops compiling here
    // until the merge decides what to do with it.
    val ReviewFinding(title, description, location, suggestion, _) = finding
    val place = location.fold("")(l => s" at ${l.text}")
    List(
      Some(s"Also reported as: $title$place"),
      Option.when(description.nonEmpty)(description),
      suggestion.map(s => s"suggestion: $s")
    ).flatten.mkString("\n")
