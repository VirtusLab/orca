package orca.review

import orca.plan.Title

/** A round's finding with the [[FindingId]] the loop tracks it under across
  * rounds, alongside the key its fix turn names it by.
  */
private[review] case class IdentifiedFinding(
    id: FindingId,
    keyed: KeyedFinding
):
  def finding: ReviewFinding = keyed.finding

  /** This finding recorded as still open, for `reason`. */
  def open(reason: OpenReason): OpenFinding =
    OpenFinding(id, finding.title, reason, finding.location)

private[review] object IdentifiedFinding:
  /** `prior` given ids of this loop's own, one per defect: each loop mints ids
    * from round one, so what two loops left open can share an id, and a defect
    * two loops left open — same title and location — is one entry, with the
    * latest reason.
    */
  def withSeedIds(prior: List[OpenFinding]): List[OpenFinding] =
    val latest = prior.map(f => defect(f.title, f.location) -> f).toMap
    prior
      .map(f => defect(f.title, f.location))
      .distinct
      .zipWithIndex
      .map((d, i) => latest(d).copy(id = FindingId.seed(i + 1)))

  /** Give each of one round's findings its id.
    *
    * A finding takes the id of the open entry it reopens: the one its `reopens`
    * names, or else the sole open entry with the same title in the same file,
    * for a reviewer that re-reports without naming the id — unless findings of
    * different defects in the round all claim that entry; then none takes it by
    * title. A finding that is one defect with a `rejected` entry and names no
    * id is a re-report of that rejection, so it takes an id by title only from
    * the sole open entry that is the same defect. Findings with the same title
    * and location are one defect and share an id: the entry any of them
    * reopens, or else a new one.
    */
  def identify(
      round: Int,
      open: List[OpenFinding],
      rejected: List[RejectedFinding],
      keyed: List[KeyedFinding]
  ): List[IdentifiedFinding] =
    val rejectedDefects = rejected.map(r => defect(r.title, r.location)).toSet
    def matchesByTitle(f: ReviewFinding): Boolean =
      f.reopens.nonEmpty || !rejectedDefects(defectOf(f))
    val idOfDefect = keyed
      .map(k =>
        k -> reopened(open, keyed.map(_.finding), matchesByTitle, k.finding)
      )
      .groupBy((k, _) => defectOf(k.finding))
      .view
      .mapValues: copies =>
        // A new id is minted from the first copy's key.
        copies
          .collectFirst { case (_, Some(id)) => id }
          .getOrElse:
            val (first, _) = copies.head
            FindingId.reported(round, first.key)
      .toMap
    keyed.map(k => IdentifiedFinding(idOfDefect(defectOf(k.finding)), k))

  /** The open entry `finding` reopens; `roundFindings` decide whether a title
    * match is contested, and only a finding `matchesByTitle` accepts takes or
    * contests an entry by title.
    */
  private def reopened(
      open: List[OpenFinding],
      roundFindings: List[ReviewFinding],
      matchesByTitle: ReviewFinding => Boolean,
      finding: ReviewFinding
  ): Option[FindingId] =
    def named(f: ReviewFinding): Option[FindingId] =
      f.reopens.filter(id => open.exists(_.id == id))
    def byTitle(f: ReviewFinding): Option[FindingId] =
      if matchesByTitle(f) then soleEntryWithTitleInFile(open, f)
      else soleEntryOfDefect(open, f)
    def uncontested(id: FindingId): Boolean =
      roundFindings
        .filter(f => named(f).contains(id) || byTitle(f).contains(id))
        .map(defectOf)
        .distinct
        .size == 1
    named(finding).orElse(byTitle(finding).filter(uncontested))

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

  private def soleEntryOfDefect(
      open: List[OpenFinding],
      finding: ReviewFinding
  ): Option[FindingId] =
    open.filter(o => defect(o.title, o.location) == defectOf(finding)) match
      case List(only) => Some(only.id)
      case _          => None

  private def defectOf(f: ReviewFinding): (String, Option[Location]) =
    defect(f.title, f.location)

  /** What makes two findings one defect: the title, compared case- and
    * whitespace-insensitively, and the location.
    */
  def defect(
      title: Title,
      location: Option[Location]
  ): (String, Option[Location]) =
    (normalisedTitle(title.value), location)
