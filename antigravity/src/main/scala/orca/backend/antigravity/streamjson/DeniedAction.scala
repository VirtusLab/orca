package orca.backend.antigravity.streamjson

/** A tool call a headless turn could not ask permission for; agy ends the turn
  * after it. Either name may be absent from the wire.
  */
private[antigravity] case class DeniedAction(
    action: Option[String],
    displayName: Option[String]
)
