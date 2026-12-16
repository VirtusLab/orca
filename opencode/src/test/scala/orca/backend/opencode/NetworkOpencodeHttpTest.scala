package orca.backend.opencode

import orca.testkit.Effects.given
import orca.OrcaFlowException
import orca.effect.{HttpClient, HttpLines, HttpResponse, Network}
import ox.{ResourceScope, supervised}

import java.io.IOException
import scala.concurrent.duration.FiniteDuration

class NetworkOpencodeHttpTest extends munit.FunSuite:

  /** Answers each GET with the next of `gets`, and every POST and PATCH with
    * `post`.
    */
  private class FakeClient(
      gets: List[() => HttpResponse],
      post: HttpResponse = HttpResponse(200, "")
  ) extends HttpClient:
    private var remaining = gets
    var getPaths: List[String] = Nil
    var closed = false
    def get(path: String, timeout: FiniteDuration)(using
        Network
    ): HttpResponse =
      getPaths = getPaths :+ path
      val next = remaining.head
      remaining = remaining.tail
      next()
    def postJson(
        path: String,
        json: String,
        timeout: FiniteDuration
    )(using Network): HttpResponse =
      post
    def patchJson(
        path: String,
        json: String,
        timeout: FiniteDuration
    )(using Network): HttpResponse =
      post
    def openLines(path: String)(using
        Network,
        ResourceScope
    ): HttpLines = new HttpLines:
      def lines(using Network): Iterator[String] = Iterator("data: x")
      def close()(using Network): Unit = closed = true

  private val healthy: () => HttpResponse = () => HttpResponse(200, "")

  test("connect polls /api/info until the server answers 200"):
    val client = new FakeClient(
      List(
        () => throw IOException("refused"),
        () => HttpResponse(503, ""),
        healthy
      )
    )
    val _ = NetworkOpencodeHttp.connect(client, "http://x")
    assertEquals(client.getPaths, List("/api/info", "/api/info", "/api/info"))

  test("postJson returns the body of a 2xx reply"):
    val client = new FakeClient(List(healthy), post = HttpResponse(201, "made"))
    val http = NetworkOpencodeHttp.connect(client, "http://x")
    assertEquals(http.postJson("/api/session", "{}"), "made")

  test("postJson throws on a non-2xx reply, naming the status"):
    val client = new FakeClient(List(healthy), post = HttpResponse(500, "boom"))
    val http = NetworkOpencodeHttp.connect(client, "http://x")
    val e = intercept[OrcaFlowException](http.postJson("/api/session", "{}"))
    assert(e.getMessage.contains("500 boom"), e.getMessage)

  test("patchJson throws on a non-2xx reply, naming the method"):
    val client = new FakeClient(List(healthy), post = HttpResponse(400, "bad"))
    val http = NetworkOpencodeHttp.connect(client, "http://x")
    val e = intercept[OrcaFlowException](http.patchJson("/api/session/s", "{}"))
    assert(
      e.getMessage.contains("PATCH /api/session/s failed: 400"),
      e.getMessage
    )

  test("getStatus is 0 when the request fails"):
    val client = new FakeClient(
      List(healthy, () => throw IOException("reset"))
    )
    val http = NetworkOpencodeHttp.connect(client, "http://x")
    assertEquals(http.getStatus("/api/session/s"), 0)

  test("interrupting the event stream closes it"):
    val client = new FakeClient(List(healthy))
    supervised:
      NetworkOpencodeHttp.connect(client, "http://x").events().interrupt()
    assert(client.closed)
