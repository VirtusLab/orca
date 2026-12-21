package orca.backend.opencode

import orca.effect.{Host, Network}
import orca.testkit.Effects.given
import orca.testkit.OpenTurn
import orca.OrcaFlowException
import orca.backend.StreamSource
import orca.agents.{
  TurnDispatch,
  BackendTag,
  AgentConfig,
  Model,
  SessionId,
  Effort,
  StructuredOutputMode,
  WireSessionId
}
import ox.{ResourceScope, supervised}

import java.util.concurrent.CountDownLatch

class OpencodeBackendTest extends munit.FunSuite:

  /** Serves a canned turn over SSE and records every call, in order. `events`
    * hands back the same canned stream each call, which starts once the prompt
    * is posted, as on a real server. `statusFor` controls what `getStatus`
    * returns for each path prefix: defaults to 404 for unknown paths.
    * `defaultModel` is the `GET /api/model/default` reply.
    */
  private class FakeHttp(
      sse: List[String],
      statusFor: String => Int = _ => 404,
      defaultModel: String = """{"data":null}"""
  ) extends OpencodeHttp:
    /** (method, path, body) */
    var calls: List[(String, String, String)] = Nil

    /** Released when the latest stream's prompt is posted. */
    private var prompted = new CountDownLatch(1)

    def posts: List[(String, String)] =
      calls.collect { case ("POST", path, body) => path -> body }
    def postJson(path: String, body: String)(using Network): String =
      calls = calls :+ ("POST", path, body)
      if path.endsWith("/prompt") then prompted.countDown()
      if path == "/api/session" then """{"data":{"id":"ses_server1"}}"""
      else ""
    def patchJson(path: String, body: String)(using Network): String =
      calls = calls :+ ("PATCH", path, body); ""
    def get(path: String)(using Network): String =
      calls = calls :+ ("GET", path, ""); defaultModel
    def events()(using Network, ResourceScope): StreamSource =
      val started = new CountDownLatch(1)
      prompted = started
      new StreamSource:
        def lines(using Host): Iterator[String] =
          started.await()
          sse.iterator
        def errorLines(using Host): Iterator[String] = Iterator.empty
        def interrupt()(using Host): Unit = started.countDown()
        def tryExitCode(using Host): Option[Int] = Some(0)
    override def getStatus(path: String)(using Network): Int = statusFor(path)

  /** Fake [[OpencodeServerHandle]] standing in for the server. `http` forces
    * `httpThunk` on every access — a test wanting to assert a spawn never
    * happens passes `fail(...)` as the thunk.
    */
  private class FakeHandle(httpThunk: => OpencodeHttp)
      extends OpencodeServerHandle:
    def http(): OpencodeHttp = httpThunk

  private def backendOn(server: OpencodeServerHandle): OpencodeBackend =
    new OpencodeBackend(server, os.pwd)

  private def data(json: String): String = s"data: $json"

  /** A one-step turn in `sessionId` replying `text`. */
  private def turn(sessionId: String, text: String): List[String] =
    def ev(tpe: String, fields: String) =
      data(s"""{"type":"$tpe","data":{"sessionID":"$sessionId"$fields}}""")
    List(
      ev(
        "session.step.started",
        ""","model":{"id":"gpt-4o-mini","providerID":"openai"}"""
      ),
      ev("session.text.delta", s""","delta":"$text""""),
      ev(
        "session.step.ended",
        ""","finish":"stop","tokens":{"input":1,"output":1},"cost":0"""
      ),
      ev("session.execution.succeeded", "")
    )

  private def fresh = SessionId.fresh[BackendTag.Opencode.type]

  test(
    "runAutonomous creates a session, sends the prompt, returns the result"
  ):
    supervised:
      val http = new FakeHttp(turn("ses_server1", "done"))
      val backend = backendOn(new FakeHandle(http))
      val client = fresh
      val result =
        backend.runAutonomous("hi", client, AgentConfig())

      assertEquals(result.output, "done")
      assertEquals(result.model, Some(Model("openai/gpt-4o-mini")))
      // The result reports the WIRE id — the server-minted ses_server1 — while
      // the client→server mapping is recorded in the registry.
      assertEquals(
        result.wireId,
        WireSessionId[BackendTag.Opencode.type]("ses_server1")
      )
      // The turn settled, so NO interrupt POST fires for this just-idle
      // session, which may be resumed next turn.
      assertEquals(
        http.posts.map(_._1),
        List("/api/session", "/api/session/ses_server1/prompt")
      )
      val (_, body) = http.posts.find(_._1.endsWith("/prompt")).get
      assert(body.endsWith("""User request:\nhi"}"""), body)

  test(
    "a turn sets the session's rules and model before prompting"
  ):
    supervised:
      val http = new FakeHttp(
        turn("ses_server1", "done"),
        defaultModel = """{"data":{"id":"haiku","providerID":"claude-agent"}}"""
      )
      val backend = backendOn(new FakeHandle(http))
      val _ = backend.runAutonomous("hi", fresh, AgentConfig())
      assertEquals(
        http.calls.take(5).map((method, path, _) => s"$method $path"),
        List(
          "POST /api/session",
          "PATCH /api/session/ses_server1",
          "GET /api/model/default",
          "POST /api/session/ses_server1/model",
          "POST /api/session/ses_server1/prompt"
        )
      )
      assertEquals(
        http.calls(1)._3,
        """{"permissions":[{"action":"question","resource":"*","effect":"deny"}]}"""
      )

  test("the turn's end clears the rules on the server session"):
    supervised:
      val http = new FakeHttp(turn("ses_server1", "done"))
      val backend = backendOn(new FakeHandle(http))
      val _ = backend.runAutonomous("hi", fresh, AgentConfig())
      assertEquals(
        http.calls.last,
        ("PATCH", "/api/session/ses_server1", """{"permissions":[]}""")
      )

  test("the prompt carries the agent's system prompt"):
    supervised:
      val http = new FakeHttp(turn("ses_server1", "done"))
      val backend = backendOn(new FakeHandle(http))
      val config = AgentConfig(systemPrompt = Some("be terse"))
      val _ = backend.runAutonomous("hi", fresh, config)
      val (_, body) = http.posts.find(_._1.endsWith("/prompt")).get
      assert(body.contains("be terse"), body)

  test("an effort without a model applies to the server's default model"):
    supervised:
      val http = new FakeHttp(
        turn("ses_server1", "done"),
        defaultModel = """{"data":{"id":"haiku","providerID":"claude-agent"}}"""
      )
      val backend = backendOn(new FakeHandle(http))
      val config = AgentConfig().copy(effort = Some(Effort.Low))
      val _ = backend.runAutonomous("hi", fresh, config)
      assert(
        http.posts.contains(
          "/api/session/ses_server1/model" ->
            """{"model":{"providerID":"claude-agent","id":"haiku","variant":"low"}}"""
        ),
        http.posts
      )

  test("a turn with a model switches the session to it"):
    supervised:
      val http = new FakeHttp(turn("ses_server1", "done"))
      val backend = backendOn(new FakeHandle(http))
      val config = AgentConfig().copy(model = Some(Model("openai/gpt-6-sol")))
      val _ = backend.runAutonomous("hi", fresh, config)
      assert(!http.calls.exists(_._2 == "/api/model/default"), http.calls)
      assert(
        http.posts.contains(
          "/api/session/ses_server1/model" ->
            """{"model":{"providerID":"openai","id":"gpt-6-sol"}}"""
        ),
        http.posts
      )

  test(
    "a second call with the same session resumes (one POST /session, two turns)"
  ):
    supervised:
      val http = new FakeHttp(turn("ses_server1", "x"))
      val backend = backendOn(new FakeHandle(http))
      val client = fresh
      val _ =
        backend.runAutonomous("one", client, AgentConfig())
      val _ =
        backend.runAutonomous("two", client, AgentConfig())
      assertEquals(http.posts.count(_._1 == "/api/session"), 1)
      assertEquals(http.posts.count(_._1.endsWith("/prompt")), 2)

  test("opencode declares RawText structured-output mode"):
    supervised:
      val backend = backendOn(new FakeHandle(new FakeHttp(Nil)))
      assertEquals(backend.structuredOutputMode, StructuredOutputMode.RawText)

  // Provider-matched, so incidental work doesn't pull in a second provider's
  // auth.
  test("an openai-led agent's cheap tier is openai luna"):
    supervised:
      val backend = backendOn(new FakeHandle(new FakeHttp(Nil)))
      assertEquals(
        backend.cheapModel(Some(Model("openai/gpt-6-sol"))),
        Some(Model("openai/gpt-6-luna"))
      )

  test("a claude-agent-led agent's cheap tier is claude-agent haiku"):
    supervised:
      val backend = backendOn(new FakeHandle(new FakeHttp(Nil)))
      assertEquals(
        backend.cheapModel(Some(Model("claude-agent/sonnet"))),
        Some(Model("claude-agent/haiku"))
      )

  test("any other agent's cheap tier is anthropic haiku"):
    supervised:
      val backend = backendOn(new FakeHandle(new FakeHttp(Nil)))
      assertEquals(
        backend.cheapModel(Some(Model("ollama/llama3.1"))),
        Some(Model("anthropic/claude-haiku-5-5"))
      )

  test("registerSession lets a later call resume that server session directly"):
    supervised:
      val http = new FakeHttp(turn("ses_X", "x"))
      val backend = backendOn(new FakeHandle(http))
      val client = fresh
      backend.sessions.register(
        client,
        WireSessionId[BackendTag.Opencode.type]("ses_X")
      )
      val _ =
        backend.runAutonomous("hi", client, AgentConfig())
      assertEquals(
        http.posts.count(_._1 == "/api/session"),
        0
      ) // resumed, not created
      assert(http.posts.exists(_._1 == "/api/session/ses_X/prompt"))

  test("an interactive turn can ask the user"):
    supervised:
      val http = new FakeHttp(turn("ses_server1", "hi"))
      val backend = backendOn(new FakeHandle(http))
      val live = OpenTurn.interactive(backend)(
        "q",
        fresh,
        "display",
        AgentConfig(),
        outputSchema = Some("""{"type":"object"}""")
      )
      assertEquals(live.canAskUser, true)
      assertEquals(
        live.outputSchema,
        Some("""{"type":"object"}""")
      ) // schema threaded through
      live.events.foreach(_ => ())
      assertEquals(live.awaitResult().toOption.get.output, "hi")

  test(
    "dispatch never spawns the server when there is no client→server " +
      "mapping (the no-spurious-spawn guarantee)"
  ):
    supervised:
      // Nothing has mapped this client id, so `dispatchFor` must
      // short-circuit WITHOUT forcing `http` — the fake
      // handle fails the test if it is ever forced.
      val backend = backendOn(
        new FakeHandle(fail("must not spawn"))
      )
      val client = fresh
      assertEquals(
        backend.sessions.dispatchFor(client).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test(
    "a probe with a rehydrated wire id spawns the server and returns its answer"
  ):
    supervised:
      // Mirrors resume: `agent.session(...)` reusing a record registers the
      // client→server mapping before any turn has touched the server, so `http`
      // has never been forced when `dispatchFor` is called. The probe must still
      // force the lazy spawn and contact the fresh server rather than
      // short-circuiting on whether it was already running.
      val http = new FakeHttp(
        Nil,
        path => if path == "/api/session/ses_server1" then 200 else 404
      )
      val backend = backendOn(new FakeHandle(http))
      val client = fresh
      backend.sessions.rehydrate(
        client,
        WireSessionId[BackendTag.Opencode.type]("ses_server1")
      )
      assertEquals(
        backend.sessions.dispatchFor(client).asTurnDispatch,
        TurnDispatch.Resumed
      )

  test(
    "an unmapped client id opens fresh even when the server is up"
  ):
    supervised:
      // Server started (would answer 200), but the probed client id was never
      // mapped to a server id, so the probe must not run on the client id.
      val existingId = "ses_server1"
      val http = new FakeHttp(
        turn(existingId, "x"),
        path => if path == s"/api/session/$existingId" then 200 else 404
      )
      val backend = backendOn(new FakeHandle(http))
      val _ =
        backend.runAutonomous("hi", fresh, AgentConfig())
      // A different, unmapped client id resolves to no server id → false.
      assertEquals(
        backend.sessions.dispatchFor(fresh).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test("probeSession returns true when getStatus is 200"):
    supervised:
      val http = new FakeHttp(
        Nil,
        path => if path == "/api/session/ses_abc" then 200 else 404
      )
      val backend = backendOn(new FakeHandle(http))
      assert(backend.probeSession("ses_abc", http))

  test("probeSession returns false when getStatus is 404"):
    supervised:
      val http = new FakeHttp(Nil, _ => 404)
      val backend = backendOn(new FakeHandle(http))
      assert(!backend.probeSession("ses_missing", http))

  test(
    "a rehydrated id opens fresh when the mapped server id is unknown to the server"
  ):
    supervised:
      val http = new FakeHttp(Nil, _ => 404)
      val backend = backendOn(new FakeHandle(http))
      val client = fresh
      backend.sessions.rehydrate(
        client,
        WireSessionId[BackendTag.Opencode.type]("ses_server1")
      )
      assertEquals(
        backend.sessions.dispatchFor(client).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test(
    "probeSession returns false when getStatus throws (verifies NonFatal catch)"
  ):
    supervised:
      val http = new FakeHttp(Nil):
        override def getStatus(path: String)(using Network): Int =
          throw new java.io.IOException("connection refused")
      val backend = backendOn(new FakeHandle(http))
      assert(!backend.probeSession("ses_abc", http))

  test(
    "a session-creation failure never opens the SSE stream (open-path leak)"
  ):
    supervised:
      var eventsOpened = false
      val http = new FakeHttp(Nil):
        override def events()(using Network, ResourceScope): StreamSource =
          eventsOpened = true
          super.events()
        override def postJson(path: String, body: String)(using
            Network
        ): String =
          if path == "/api/session" then
            throw new OrcaFlowException("boom: session create failed")
          else super.postJson(path, body)
      val backend = backendOn(new FakeHandle(http))
      val _ = intercept[OrcaFlowException]:
        backend.runAutonomous("hi", fresh, AgentConfig())
      assert(
        !eventsOpened,
        "GET /api/event must not open when POST /api/session throws"
      )

  test("a session-setup failure never opens the SSE stream"):
    supervised:
      var eventsOpened = false
      val http = new FakeHttp(Nil):
        override def events()(using Network, ResourceScope): StreamSource =
          eventsOpened = true
          super.events()
        override def patchJson(path: String, body: String)(using
            Network
        ): String = throw new OrcaFlowException("boom: PATCH failed")
      val backend = backendOn(new FakeHandle(http))
      val _ = intercept[OrcaFlowException]:
        backend.runAutonomous("hi", fresh, AgentConfig())
      assert(!eventsOpened, "GET /api/event must not open when setup throws")
