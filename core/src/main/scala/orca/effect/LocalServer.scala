package orca.effect

import ox.Ox
import sttp.shared.Identity
import sttp.tapir.server.ServerEndpoint
import sttp.tapir.server.netty.sync.NettySyncServer

import scala.concurrent.duration.{DurationInt, FiniteDuration}

/** The Netty binding behind [[Network.serveLocal]]. */
private[effect] object LocalServer:

  def serve(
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
