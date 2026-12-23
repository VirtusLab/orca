package orca.review

import orca.json.{JsonData, given}
import orca.runlog.FindingCounter

/** A reported finding with its [[FindingId]]: what the screen, the scope
  * arbiter and the fixer name it by. [[IdentifiedFinding.identify]] settles the
  * id once the whole round has reported; until then it is the one
  * [[IdentifiedFinding.reported]] gave it.
  */
private[review] case class IdentifiedFinding(
    id: FindingId,
    origin: FindingOrigin,
    finding: ReviewFinding
) derives JsonData:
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
        origin,
        f
      )

  /** What earlier reviews left open, as the entries a review starts from. A
    * defect two of them left open — same title and location — is one entry,
    * under its first id, its records folded in order ([[refreshedEntry]]). An
    * unnumbered id ([[OpenFinding.custom]]) is too long for a reviewer to copy,
    * so that entry gets a number, as does one whose id an entry before it has.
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

  /** Settle the ids of one round's findings, each as [[reported]].
    *
    * A finding takes the id of the open entry it reopens: the one its `reopens`
    * names, or else the sole open entry that is the same defect — unless a
    * finding of a different defect names that entry. A gated finding also takes
    * the sole open entry with its title in its file, so it keeps its id when a
    * fix moves its line — unless a finding of a different defect claims that
    * entry too. A reviewed finding at another location takes an open id only
    * through `reopens`: it may re-report a rejected finding, which must not
    * take the id of an unrelated entry with the same title. Findings with the
    * same title and location are one defect and share an id: the entry any of
    * them reopens, or else the first copy's.
    */
  def identify(
      open: List[OpenFinding],
      findings: List[IdentifiedFinding]
  ): List[IdentifiedFinding] =
    def named(k: IdentifiedFinding): Option[FindingId] =
      reopenedByName(open, k.finding)
    def sameDefect(k: IdentifiedFinding): Option[FindingId] =
      soleEntryOfDefect(open, k.finding)
    def inFile(k: IdentifiedFinding): Option[FindingId] =
      k.origin match
        case FindingOrigin.Gate(_)  => soleEntryWithTitleInFile(open, k.finding)
        case FindingOrigin.Reviewer => None
    def anyClaim(k: IdentifiedFinding): List[FindingId] =
      (named(k) ++ sameDefect(k) ++ inFile(k)).toList
    def claimedByAnotherDefect(
        k: IdentifiedFinding,
        claims: IdentifiedFinding => Iterable[FindingId]
    )(id: FindingId): Boolean =
      findings.exists(o =>
        o.finding.defect != k.finding.defect && claims(o).exists(_ == id)
      )
    def reopened(k: IdentifiedFinding): Option[FindingId] =
      named(k)
        .orElse(sameDefect(k).filterNot(claimedByAnotherDefect(k, named)))
        .orElse(inFile(k).filterNot(claimedByAnotherDefect(k, anyClaim)))
    val idOfDefect = findings
      .map(k => k -> reopened(k))
      .groupBy((k, _) => k.finding.defect)
      .view
      .mapValues: copies =>
        copies
          .collectFirst { case (_, Some(id)) => id }
          .getOrElse(copies.head._1.id)
      .toMap
    findings.map(k => k.copy(id = idOfDefect(k.finding.defect)))

  private def reopenedByName(
      open: List[OpenFinding],
      finding: ReviewFinding
  ): Option[FindingId] =
    finding.reopens.filter(id => open.exists(_.id == id))

  private def soleEntryOfDefect(
      open: List[OpenFinding],
      finding: ReviewFinding
  ): Option[FindingId] =
    open.filter(o => o.defect == finding.defect) match
      case List(only) => Some(only.id)
      case _          => None

  private def soleEntryWithTitleInFile(
      open: List[OpenFinding],
      finding: ReviewFinding
  ): Option[FindingId] =
    open.filter(o =>
      normalisedTitle(o.title.value) == normalisedTitle(finding.title.value) &&
        o.location.map(_.file) == finding.location.map(_.file)
    ) match
      case List(only) => Some(only.id)
      case _          => None
