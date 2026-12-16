package orca.effect

import language.experimental.captureChecking

import orca.concurrency.useInScope
import ox.ResourceScope

import java.io.{BufferedReader, InputStreamReader}
import java.net.URI
import java.net.http.{
  HttpClient as JHttpClient,
  HttpRequest,
  HttpResponse as JHttpResponse
}
import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters.*

/** A status and the body, decoded with the Content-Type charset (UTF-8 when
  * absent or unsupported).
  */
final case class HttpResponse(status: Int, body: String):
  def isSuccess: Boolean = status / 100 == 2

/** An open response body read as lines, e.g. a server-sent-event stream. */
trait HttpLines:
  /** Ends at the body's end; throws `java.io.IOException` once [[close]]d or
    * once the reading thread is interrupted.
    */
  def lines(using Network): Iterator[String]

  /** Closes the stream before its scope ends, unblocking a thread reading
    * [[lines]]. Callable from any thread, more than once.
    */
  def close()(using Network): Unit

/** Requests to one server, from [[Network.httpClient]]. `path` is appended to
  * the base URL. Transport failures and timeouts throw `java.io.IOException`.
  */
trait HttpClient:
  def get(path: String, timeout: FiniteDuration)(using Network): HttpResponse
  def postJson(path: String, json: String, timeout: FiniteDuration)(using
      Network
  ): HttpResponse
  def patchJson(path: String, json: String, timeout: FiniteDuration)(using
      Network
  ): HttpResponse

  /** Returns once headers arrive, whatever the status; no timeout bounds the
    * body. The stream is closed when the enclosing scope ends, if not before.
    */
  def openLines(path: String)(using Network, ResourceScope): HttpLines

/** The `java.net.http` binding behind [[Network.httpClient]]. */
private[effect] final class JdkHttpClient(
    baseUrl: String,
    user: String,
    password: String
) extends HttpClient:

  // HTTP/1.1: a cleartext h2c upgrade hangs some servers (opencode) on a POST
  // with a body.
  private val client: JHttpClient =
    JHttpClient.newBuilder().version(JHttpClient.Version.HTTP_1_1).build()

  // Preemptive: java.net.http's `Authenticator` only answers a challenge.
  private val authHeader: String =
    "Basic " + Base64.getEncoder.encodeToString(
      s"$user:$password".getBytes(StandardCharsets.UTF_8)
    )

  def get(path: String, timeout: FiniteDuration)(using Network): HttpResponse =
    send(request(path).timeout(timeout.toJava).GET().build())

  def postJson(path: String, json: String, timeout: FiniteDuration)(using
      Network
  ): HttpResponse =
    sendJson("POST", path, json, timeout)

  def patchJson(path: String, json: String, timeout: FiniteDuration)(using
      Network
  ): HttpResponse =
    sendJson("PATCH", path, json, timeout)

  private def sendJson(
      method: String,
      path: String,
      json: String,
      timeout: FiniteDuration
  ): HttpResponse =
    send(
      request(path)
        .timeout(timeout.toJava)
        .header("Content-Type", "application/json")
        .method(method, HttpRequest.BodyPublishers.ofString(json))
        .build()
    )

  def openLines(path: String)(using Network, ResourceScope): HttpLines =
    // A request timeout would also bound reading the body on newer JDKs.
    val body = useInScope(
      client
        .send(
          request(path).GET().build(),
          JHttpResponse.BodyHandlers.ofInputStream()
        )
        .body()
    )(_.close())
    val reader =
      new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))
    new HttpLines:
      def lines(using Network): Iterator[String] =
        Iterator.continually(reader.readLine()).takeWhile(_ != null)
      // Closing the body stream unblocks a parked `readLine`; closing an
      // `ofLines` stream does not.
      def close()(using Network): Unit = body.close()

  /** Abandons in-flight requests. */
  def shutdown(): Unit = client.shutdownNow()

  private def send(req: HttpRequest): HttpResponse =
    val resp = client.send(req, JHttpResponse.BodyHandlers.ofString())
    HttpResponse(resp.statusCode(), resp.body())

  private def request(path: String): HttpRequest.Builder =
    HttpRequest
      .newBuilder(URI.create(baseUrl + path))
      .header("Authorization", authHeader)
