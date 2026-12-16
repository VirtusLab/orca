package orca.backend.antigravity.streamjson

/** A tool call a headless turn could not ask permission for; agy ends the turn
  * after it.
  */
private[antigravity] case class DeniedAction(
    action: String,
    displayName: String
)
