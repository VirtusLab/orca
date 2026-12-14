package orca.effect

import language.experimental.captureChecking

import caps.assumeSafe
import ox.{Ox, ResourceScope}
import sttp.shared.Identity
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.netty.sync.NettySyncServer

import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.annotation.implicitNotFound

/** Authority to open network connections and bind local servers. */
@assumeSafe
@implicitNotFound(
  "No Network in scope: declare `(using Network)`, or `(using Host)` in flow code"
)
final class Network private () extends caps.SharedCapability:

  /** Serves `endpoints` on `127.0.0.1` at an ephemeral port until the enclosing
    * scope ends, and returns the port. Requests are handled in forks of that
    * scope. A failure to stop the server is logged, not thrown.
    */
  def serveLocal(
      endpoints: List[ServerEndpoint[Any, Identity]],
      requestTimeout: FiniteDuration
  )(using Ox): Int =
    NettySyncServer()
      .host("127.0.0.1")
      .port(0)
      .modifyConfig(
        // Netty requires the idle timeout to exceed the request timeout.
        _.requestTimeout(requestTimeout)
          .idleTimeout(requestTimeout + 1.minute)
      )
      .addEndpoints(endpoints)
      .start()
      .port

  /** An HTTP/1.1 client for the server at `baseUrl`, sending Basic auth
    * preemptively on every request. Shut down when the enclosing scope ends,
    * abandoning in-flight requests and open line streams.
    */
  def httpClient(baseUrl: String, user: String, password: String)(using
      ResourceScope
  ): HttpClient =
    ox.useInScope(JdkHttpClient(baseUrl, user, password))(_.shutdown())

object Network:
  @assumeSafe
  given fromHost(using h: Host): (Network^{h}) = h.net

  /** For wiring and tests only: safe code cannot call this. */
  private[orca] def ambient: Network = new Network()
