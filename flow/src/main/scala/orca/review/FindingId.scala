package orca.review

import com.github.plokhotnyuk.jsoniter_scala.core.{
  JsonReader,
  JsonValueCodec,
  JsonWriter
}
import orca.plan.Title
import orca.runlog.FindingCounter
import sttp.tapir.Schema

/** The run's name for one finding, `F<n>`, stable across rounds and reviews: a
  * reviewer re-reporting a finding it was shown names its id in
  * [[ReviewFinding.reopens]], so a reworded title is still the same finding,
  * and two findings sharing a title stay two. A flow's own open findings
  * ([[OpenFinding.custom]]) carry unnumbered ids, until a review they seed
  * numbers them.
  */
opaque type FindingId = String

object FindingId:
  private[orca] def apply(s: String): FindingId = s
  extension (id: FindingId)
    def value: String = id

    /** The `n` of `F<n>`; `None` for an unnumbered id. */
    private[review] def number: Option[Int] =
      Option
        .when(id.startsWith(NumberPrefix))(id.drop(NumberPrefix.length))
        .flatMap(_.toIntOption)

  /** An id no other finding of the run has. */
  private[review] def next(counter: FindingCounter): FindingId =
    s"$NumberPrefix${counter.nextFinding()}"

  private val NumberPrefix: String = "F"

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
