package orca.backend.antigravity

/** `agy conversations list`, the listing of agy's global conversation store,
  * read by the backend's resume probe.
  */
private[antigravity] object AntigravityConversations:

  /** Lists every conversation; agy's default `--limit` is 20. */
  val listArgv: Seq[String] =
    Seq("agy", "conversations", "list", "--limit", "0")

  /** Whether `listing` (the command's stdout) has a row whose first column is
    * `id`. Rows start with the full id (agy 1.5.32).
    */
  def contains(listing: String, id: String): Boolean =
    listing.linesIterator.exists(_.split("\\s+").headOption.contains(id))
