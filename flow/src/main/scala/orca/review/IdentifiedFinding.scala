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
