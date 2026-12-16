package orca.backend.opencode

import orca.backend.StreamSource
import orca.effect.Network
import ox.ResourceScope

/** The OpenCode HTTP server as the backend consumes it (ADR 0014): JSON POST
  * and PATCH calls (session setup, prompt, question/permission replies) and the
  * `GET /api/event` SSE stream as a [[StreamSource]].
  *
  * A small seam so [[OpencodeTurn]] and [[OpencodeBackend]] are testable
  * without a live server — implemented by [[NetworkOpencodeHttp]], stubbed in
  * tests.
  */
private[opencode] trait OpencodeHttp:
  /** POST a JSON `body` to `path` (relative to the server base, e.g.
    * `/api/session/ses_x/prompt`); returns the response body. Throws an
    * [[orca.OrcaFlowException]] on a non-2xx response.
    */
  def postJson(path: String, body: String)(using Network): String

  /** GET `path` and return the response body. Throws an
    * [[orca.OrcaFlowException]] on a non-2xx response.
    */
  def get(path: String)(using Network): String

  /** [[postJson]] as a PATCH. */
  def patchJson(path: String, body: String)(using Network): String

  /** Open `GET /api/event` as a source of raw SSE lines. This is the whole
    * server's firehose; the decoder filters it to its own session id (the
    * endpoint offers no session-precise narrowing). The stream closes when the
    * enclosing scope ends, if not interrupted before.
    */
  def events()(using Network, ResourceScope): StreamSource

  /** GET `path` (relative to the server base) and return the HTTP status code.
    * Returns 0 when the server is unreachable or the request fails for any
    * reason — callers treat any non-200 as "session not found".
    */
  def getStatus(path: String)(using Network): Int = 0
