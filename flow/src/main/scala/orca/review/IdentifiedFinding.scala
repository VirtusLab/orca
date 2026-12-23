package orca.review

import orca.json.{JsonData, given}
import orca.runlog.FindingCounter

/** A reported finding with its [[FindingId]] and everyone who reported it: what
  * the screen, the scope arbiter and the fixer name it by.
  * [[IdentifiedFinding.identify]] settles the id once the whole round has
  * reported; until then it is the one [[IdentifiedFinding.reported]] gave it.
  */
private[review] case class IdentifiedFinding(
    id: FindingId,
    origins: List[FindingOrigin],
    finding: ReviewFinding
) derives JsonData:
  /** The gates that reported this finding. */
  def gates: List[GateSource] =
    origins.collect { case FindingOrigin.Gate(source) => source }

  /** This finding recorded as still open, for `reason`. */
  def open(reason: OpenReason): OpenFinding =
    OpenFinding(id, finding.title, reason, finding.location)

/** Who reported a finding: a reviewer, or a gate. */
private[review] enum FindingOrigin derives JsonData:
  case Reviewer
  case Gate(source: GateSource)

private[review] object IdentifiedFinding:
  /** What one agent or check reported, each finding under the id of the entry
    * of `open` its `reopens` names, or else under a new one. Doesn't wait for
    * the rest of the round, so an agent's findings can be shown as soon as it
    * finishes.
    */
  def reported(
      counter: FindingCounter,
      origin: FindingOrigin,
      open: List[OpenFinding],
      findings: List[ReviewFinding]
  ): List[IdentifiedFinding] =
    findings.map: f =>
      IdentifiedFinding(
        reopenedByName(open, f).getOrElse(FindingId.next(counter)),
        List(origin),
        f
      )

  /** What earlier reviews left open, as the entries a review starts from. A
    * check failing in two of them left the same title and location twice: that
    * is one entry, under its first id, its records folded in order
    * ([[refreshedEntry]]). An unnumbered id ([[OpenFinding.custom]]) is too
    * long for a reviewer to copy, so that entry gets a number, as does one
    * whose id an entry before it has.
    */
  def seeds(
      counter: FindingCounter,
      prior: List[OpenFinding]
  ): List[OpenFinding] =
    // A lost event log restarts the count, and a new finding under an open
    // entry's id would replace that entry.
    counter.skipTo(prior.flatMap(_.id.number).maxOption.getOrElse(0))
    val byDefect = prior.groupBy(_.defect)
    prior
      .map(_.defect)
      .distinct
      .map: d =>
        val records = byDefect(d)
        records
          .reduceLeft((earlier, latest) =>
            refreshedEntry(earlier = earlier, latest = latest)
          )
          .copy(id = records.head.id)
      .foldLeft(List.empty[OpenFinding]): (seeded, f) =>
        val keepsId = f.id.number.isDefined && !seeded.exists(_.id == f.id)
        seeded :+
          (if keepsId then f else f.copy(id = FindingId.next(counter)))

  /** One round's findings, each as [[reported]], as one entry per id: a finding
    * that repeats an open entry takes that entry's id, and those sharing an id
    * are merged ([[merged]]).
    *
    * A reviewer's finding repeats only the entry its `reopens` names; one that
    * names none is new, for the scope arbiter to compare with the rest. Lint
    * and checks word a failure the same way every run, so theirs also repeat
    * the sole open entry with their title at their location, or else the sole
    * one with it in their file, as a fix can move the line — unless another
    * gate finding has that title in that file too.
    */
  def identify(
      open: List[OpenFinding],
      findings: List[IdentifiedFinding]
  ): List[IdentifiedFinding] =
    val gated = findings.filter(_.gates.nonEmpty).map(_.finding)
    val settled = findings.map: k =>
      val repeated = reopenedByName(open, k.finding).orElse:
        if k.gates.isEmpty then None
        else repeatedByGate(open, k.finding, gated)
      repeated.fold(k)(id => k.copy(id = id))
    val byId = settled.groupBy(_.id)
    settled.map(_.id).distinct.map(id => merged(byId(id)))

  /** `copies`, reports of one finding, as one: the first gate's copy, or else
    * the first one, with what the others say added to its description. A gate's
    * title is kept because the next round matches on it.
    */
  private def merged(copies: List[IdentifiedFinding]): IdentifiedFinding =
    val lead = copies.find(_.gates.nonEmpty).getOrElse(copies.head)
    val details = copies.filterNot(_ eq lead).map(c => detail(c.finding))
    lead.copy(
      origins = copies.flatMap(_.origins).distinct,
      finding = lead.finding.copy(description =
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

  private def repeatedByGate(
      open: List[OpenFinding],
      finding: ReviewFinding,
      gated: List[ReviewFinding]
  ): Option[FindingId] =
    def inFile(d: Defect): Boolean =
      d.normalisedTitle == finding.defect.normalisedTitle &&
        d.location.map(_.file) == finding.location.map(_.file)
    val entries = open.filter(o => inFile(o.defect))
    entries.filter(_.defect == finding.defect) match
      case List(exact) => Some(exact.id)
      case _           =>
        val contested =
          gated.exists(o => o.defect != finding.defect && inFile(o.defect))
        entries match
          case List(only) if !contested => Some(only.id)
          case _                        => None

  private def reopenedByName(
      open: List[OpenFinding],
      finding: ReviewFinding
  ): Option[FindingId] =
    finding.reopens.filter(id => open.exists(_.id == id))
