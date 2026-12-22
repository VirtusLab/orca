package orca.review

import com.github.plokhotnyuk.jsoniter_scala.core.{
  JsonReader,
  JsonValueCodec,
  JsonWriter
}
import orca.plan.Title
import sttp.tapir.Schema

/** A review loop's name for one finding, stable across its rounds: a reviewer
  * re-reporting an open finding names its id in [[ReviewFinding.reopens]], so a
  * reworded title is still the same finding, and two findings sharing a title
  * stay two. No two loops of a run mint the same id ([[LoopTag]]). A flow's own
  * open findings ([[OpenFinding.custom]]) carry ids of their own, which never
  * equal a loop's.
  */
opaque type FindingId = String

object FindingId:
  private[orca] def apply(s: String): FindingId = s
  extension (id: FindingId) def value: String = id

  /** The id of a new finding: the key it was first reported under. */
  private[review] def reported(key: FindingKey): FindingId = key.value

  /** The id of the `n`-th (1-based) finding `loop` was seeded with. */
  private[review] def seed(loop: LoopTag, n: Int): FindingId =
    s"${loop.value}.S$n"

  /** The id of a finding a flow records itself — the same for two findings
    * exactly when they are one defect: same title and location.
    */
  private[review] def custom(
      title: Title,
      location: Option[Location]
  ): FindingId =
    s"C:${normalisedTitle(title.value)}@${location.fold("")(_.text)}"

  given JsonValueCodec[FindingId] with
    def decodeValue(in: JsonReader, default: FindingId): FindingId =
      in.readString(default)
    def encodeValue(value: FindingId, out: JsonWriter): Unit =
      out.writeVal(value)
    def nullValue: FindingId = null

  given Schema[FindingId] = orca.json.JsonData.stringSchema[FindingId]

/** Where one report of a finding appeared in a run, and the name the scope
  * arbiter and the fixer echo for it. A finding reported again gets a new key
  * but keeps its [[FindingId]].
  */
private[review] opaque type FindingKey = String

private[review] object FindingKey:
  def apply(s: String): FindingKey = s
  extension (key: FindingKey) def value: String = key

  /** The key of the `n`-th finding of a round's `agent`-th agent (both
    * 1-based): `<loop tag>.R<round>.I<agent>.<n>`.
    */
  def reported(round: ReviewRound, agent: Int, n: Int): FindingKey =
    s"${round.loop.value}.R${round.number}.I$agent.$n"

  given JsonValueCodec[FindingKey] with
    def decodeValue(in: JsonReader, default: FindingKey): FindingKey =
      in.readString(default)
    def encodeValue(value: FindingKey, out: JsonWriter): Unit =
      out.writeVal(value)
    def nullValue: FindingKey = null

  given Schema[FindingKey] = orca.json.JsonData.stringSchema[FindingKey]
