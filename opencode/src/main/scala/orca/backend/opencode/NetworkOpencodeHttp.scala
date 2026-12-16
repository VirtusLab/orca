package orca.backend.opencode

import orca.OrcaFlowException
import orca.backend.StreamSource
import orca.effect.{Clock, Host, HttpClient, HttpResponse, Network}
import orca.prelude.{DurationInt, NonFatal}
import ox.ResourceScope

import scala.concurrent.duration.FiniteDuration

/** [[OpencodeHttp]] over [[Network.httpClient]] (ADR 0014). */
private[opencode] object NetworkOpencodeHttp:

  /** Bounds a request/response call, so a hung server fails it rather than
    * blocking the caller (e.g. a turn cancel's abort POST).
    */
  private val RequestTimeout: FiniteDuration = 30.seconds

  /** A health ping is retried, so a hung one should give way to the next. */
  private val PingTimeout: FiniteDuration = 1.second

  /** A client for an already-listening server, once `GET /api/info` answers
    * (the bind line can precede readiness, e.g. a first-run DB migration).
    * Throws if it never does. The client lives until the enclosing scope ends.
    */
  def start(baseUrl: String, password: String)(using
      ResourceScope,
      Clock,
      Network
  ): OpencodeHttp =
    // User is the server default; the password reached it via the spawn env.
    connect(summon[Network].httpClient(baseUrl, "opencode", password), baseUrl)

  /** [[start]] over an already-built `client`. */
  private[opencode] def connect(
      client: HttpClient,
      baseUrl: String
  )(using Clock, Network): OpencodeHttp =
    awaitHealthy(client, baseUrl, attempts = 50, delay = 200.millis)
    new NetworkOpencodeHttp(client)

  private def awaitHealthy(
      client: HttpClient,
      baseUrl: String,
      attempts: Int,
      delay: FiniteDuration
  )(using clock: Clock, net: Network): Unit =
    val healthy = (0 until attempts).exists: attempt =>
      if attempt > 0 then clock.sleep(delay)
      pingOk(client)
    if !healthy then
      throw OrcaFlowException(
        s"opencode server at $baseUrl never became healthy"
      )

  private def pingOk(client: HttpClient)(using Network): Boolean =
    try client.get("/api/info", PingTimeout).status == 200
    catch case NonFatal(_) => false

private[opencode] final class NetworkOpencodeHttp(client: HttpClient)
    extends OpencodeHttp:
  import NetworkOpencodeHttp.RequestTimeout

  def postJson(path: String, body: String)(using Network): String =
    bodyOf("POST", path, client.postJson(path, body, RequestTimeout))

  def get(path: String)(using Network): String =
    bodyOf("GET", path, client.get(path, RequestTimeout))

  def patchJson(path: String, body: String)(using Network): String =
    bodyOf("PATCH", path, client.patchJson(path, body, RequestTimeout))

  private def bodyOf(
      method: String,
      path: String,
      reply: HttpResponse
  ): String =
    if reply.isSuccess then reply.body
    else
      throw OrcaFlowException(
        s"opencode $method $path failed: ${reply.status} ${reply.body}"
      )

  override def getStatus(path: String)(using Network): Int =
    try client.get(path, RequestTimeout).status
    catch case NonFatal(_) => 0

  def events()(using Network, ResourceScope): StreamSource =
    val stream = client.openLines("/api/event")
    new StreamSource:
      // h.net, not events()'s Network: this object must not capture that one.
      def lines(using h: Host): Iterator[String] = stream.lines(using h.net)
      def errorLines(using Host): Iterator[String] = Nil.iterator
      def interrupt()(using h: Host): Unit = stream.close()(using h.net)
      def tryExitCode(using Host): Option[Int] = Some(0)
