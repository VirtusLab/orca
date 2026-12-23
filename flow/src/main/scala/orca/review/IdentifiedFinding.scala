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

  /** This finding rejected as not a problem, for `reason`. */
  def rejected(reason: String): RejectedFinding =
    RejectedFinding(id, finding.title, finding.location, reason)

/** Who reported a finding: a reviewer, or a gate. */
private[review] enum FindingOrigin derives JsonData:
  case Reviewer
  case Gate(source: GateSource)

/** What a review has recorded so far, which a new report may repeat. */
private[review] case class RecordedFindings(
    open: List[OpenFinding],
    notAProblem: List[RejectedFinding]
):
  def contains(id: FindingId): Boolean =
    open.exists(_.id == id) || notAProblem.exists(_.id == id)

private[review] object RecordedFindings:
  val empty: RecordedFindings = RecordedFindings(Nil, Nil)

private[review] object IdentifiedFinding:
  /** What one agent or check reported, each finding under the id of the entry
    * of `recorded` its `reopens` names, or else under a new one. Doesn't wait
    * for the rest of the round, so an agent's findings can be shown as soon as
    * it finishes.
    */
  def reported(
      counter: FindingCounter,
      origin: FindingOrigin,
      recorded: RecordedFindings,
      findings: List[ReviewFinding]
  ): List[IdentifiedFinding] =
    findings.map: f =>
      IdentifiedFinding(
        reopenedByName(recorded, f).getOrElse(FindingId.next(counter)),
        List(origin),
        f
      )

  /** What earlier reviews recorded, as what a review starts from.
    *
    * A check failing in two of them left the same title and location open
    * twice: that is one entry, under its first id, its records folded in order
    * ([[refreshedEntry]]). An unnumbered id ([[OpenFinding.custom]]) is too
    * long for a reviewer to copy, so that entry gets a number, as does any
    * whose id an entry before it has.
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
    val byDefect = open.groupBy(_.defect)
    val merged = open
      .map(_.defect)
      .distinct
      .map: d =>
        val records = byDefect(d)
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

  /** One round's findings, each as [[reported]], as one entry per id: a finding
    * that repeats an entry of `recorded` takes that entry's id, and those
    * sharing an id are merged ([[merged]]).
    *
    * A reviewer's finding repeats only the entry its `reopens` names; one that
    * names none is new, for the scope arbiter to compare with the rest. Lint
    * and checks aren't shown the entries, so theirs also repeat the sole entry
    * with their title at their location, or else the sole one with it in their
    * file, as a fix can move the line — unless another gate finding has that
    * title in that file too. Each step tries the open entries before the
    * rejected ones.
    */
  def identify(
      recorded: RecordedFindings,
      findings: List[IdentifiedFinding]
  ): List[IdentifiedFinding] =
    val gated = findings.filter(_.gates.nonEmpty).map(_.finding)
    val settled = findings.map: k =>
      val repeated = reopenedByName(recorded, k.finding).orElse:
        if k.gates.isEmpty then None
        else repeatedByGate(recorded, k.finding, gated)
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
      recorded: RecordedFindings,
      finding: ReviewFinding,
      gated: List[ReviewFinding]
  ): Option[FindingId] =
    val open = recorded.open.map(o => (o.id, o.defect))
    val rejected = recorded.notAProblem.map(r => (r.id, r.defect))

    def sole(
        entries: List[(FindingId, Defect)],
        matches: Defect => Boolean
    ): Option[FindingId] =
      entries.filter((_, d) => matches(d)) match
        case List((only, _)) => Some(only)
        case _               => None

    def exact(d: Defect): Boolean = d == finding.defect
    def inFile(d: Defect): Boolean =
      d.normalisedTitle == finding.defect.normalisedTitle &&
        d.location.map(_.file) == finding.location.map(_.file)
    def contested: Boolean =
      gated.exists(o => !exact(o.defect) && inFile(o.defect))

    sole(open, exact)
      .orElse(sole(rejected, exact))
      .orElse:
        if contested then None
        else sole(open, inFile).orElse(sole(rejected, inFile))

  private def reopenedByName(
      recorded: RecordedFindings,
      finding: ReviewFinding
  ): Option[FindingId] =
    finding.reopens.filter(recorded.contains)
