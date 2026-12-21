package orca.backend.antigravity.streamjson

/** Identifies one step, and so one tool call: agy reports a call's `ACTIVE` and
  * its `DONE`/`ERROR` under the same pair, and gives the call no other id.
  */
private[antigravity] case class StepRef(conversationId: String, index: Int)
