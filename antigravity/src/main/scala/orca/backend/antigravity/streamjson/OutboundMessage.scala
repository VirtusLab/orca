package orca.backend.antigravity.streamjson

import orca.json.JsonCodec

/** What orca writes to agy's stdin under `--input-format stream-json`. */
private[antigravity] object OutboundMessage:

  /** The prompt as one `user` event, without a trailing newline. */
  def user(prompt: String): String =
    JsonCodec.writeString(UserWire("user", UserMessage(prompt)))

  private case class UserMessage(content: String) derives JsonCodec

  private case class UserWire(event: String, message: UserMessage)
      derives JsonCodec
