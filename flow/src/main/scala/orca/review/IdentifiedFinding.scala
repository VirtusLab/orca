package orca.review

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
    * two loops left open — same title and location — is one entry, its records
    * folded in order ([[refreshedEntry]]).
    */
  def withSeedIds(prior: List[OpenFinding]): List[OpenFinding] =
    val byDefect = prior.groupBy(_.defect)
    prior
      .map(_.defect)
      .distinct
      .zipWithIndex
      .map((d, i) =>
        byDefect(d)
          .reduceLeft((earlier, latest) =>
            refreshedEntry(earlier = earlier, latest = latest)
          )
          .copy(id = FindingId.seed(i + 1))
      )

  /** Give each of one round's findings its id.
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
    * them reopens, or else a new one.
    */
  def identify(
      round: Int,
      open: List[OpenFinding],
      findings: List[KeyedFinding]
  ): List[IdentifiedFinding] =
    def named(k: KeyedFinding): Option[FindingId] =
      k.finding.reopens.filter(id => open.exists(_.id == id))
    def sameDefect(k: KeyedFinding): Option[FindingId] =
      soleEntryOfDefect(open, k.finding)
    def inFile(k: KeyedFinding): Option[FindingId] =
      k.origin match
        case FindingOrigin.Gate(_)  => soleEntryWithTitleInFile(open, k.finding)
        case FindingOrigin.Reviewer => None
    def anyClaim(k: KeyedFinding): List[FindingId] =
      (named(k) ++ sameDefect(k) ++ inFile(k)).toList
    def claimedByAnotherDefect(
        k: KeyedFinding,
        claims: KeyedFinding => Iterable[FindingId]
    )(id: FindingId): Boolean =
      findings.exists(o =>
        o.finding.defect != k.finding.defect && claims(o).exists(_ == id)
      )
    def reopened(k: KeyedFinding): Option[FindingId] =
      named(k)
        .orElse(sameDefect(k).filterNot(claimedByAnotherDefect(k, named)))
        .orElse(inFile(k).filterNot(claimedByAnotherDefect(k, anyClaim)))
    val idOfDefect = findings
      .map(k => k -> reopened(k))
      .groupBy((k, _) => k.finding.defect)
      .view
      .mapValues: copies =>
        // A new id is minted from the first copy's key.
        copies
          .collectFirst { case (_, Some(id)) => id }
          .getOrElse:
            val (first, _) = copies.head
            FindingId.reported(round, first.key)
      .toMap
    findings.map(k => IdentifiedFinding(idOfDefect(k.finding.defect), k))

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
