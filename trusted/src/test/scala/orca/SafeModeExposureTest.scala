package orca

import orca.testkit.Dotc

/** Pins the boundary of safe mode: safe code affects the outside world only
  * through a capability it was given.
  *
  * Compiles fixtures in safe mode with the real compiler. Each NEGATIVE fixture
  * must fail: referencing an effect implementation, os-lib directly or a
  * capability's `live` mint fails with a safe-mode error naming the symbol, and
  * a `Ref` update, an MCP tool or an actor that captures a capability, typed as
  * pure, fails capture checking. The POSITIVE fixtures, using the capabilities
  * and facades as safe code does, must compile cleanly.
  *
  * A NEGATIVE fixture that compiles means safe code can now reach an effect
  * unchecked: fix the code that exposed it, not the test. A POSITIVE fixture
  * that fails means a capability or facade no longer works from safe code: fix
  * it, or update the fixture if the API changed on purpose.
  *
  * Fixtures sit in `package orca.fixture`, so a `private[orca]` symbol fails
  * for being unsafe, not for being inaccessible.
  */
class SafeModeExposureTest extends munit.FunSuite:

  private def safeFixture(body: String): String =
    fixtureIn("orca.fixture", body)

  private def fixtureIn(pkg: String, body: String): String =
    s"""package $pkg
       |import language.experimental.safe
       |$body
       |""".stripMargin

  /** What each fixture reaches, the symbol its error must name, the package it
    * sits in, and the code. A `private[effect]` symbol is reached from
    * `orca.effect`, so it too fails for being unsafe.
    */
  private val unreachable: List[(String, String, String, String)] = List(
    (
      "an effect implementation",
      "QuietProc",
      "orca.fixture",
      "def f(cwd: os.Path): Int = orca.subprocess.QuietProc.call(Seq(\"true\"), cwd).exitCode"
    ),
    (
      "the piped subprocess implementation",
      "OsPipedSubProcess",
      "orca.fixture",
      "def f(cwd: os.Path): orca.subprocess.PipedCliProcess = orca.subprocess.OsPipedSubProcess.spawn(Seq(\"true\"), Map.empty, cwd)"
    ),
    (
      "the subprocess start behind every child",
      "Spawn",
      "orca.fixture",
      "def f(cwd: os.Path): Int = orca.subprocess.Spawn.inheritingStdio(Seq(\"true\"), cwd)"
    ),
    (
      "the process scan behind a spawned process",
      "CookieScan",
      "orca.fixture",
      "def f(c: orca.subprocess.EnvCookie): Int = orca.subprocess.CookieScan.carrying(c).size"
    ),
    (
      "the HTTP client implementation",
      "JdkHttpClient",
      "orca.effect",
      "def f(): HttpClient = JdkHttpClient(\"http://127.0.0.1:1\", \"u\", \"p\")"
    ),
    (
      "os-lib directly",
      "read",
      "orca.fixture",
      "def f(p: os.Path): String = os.read(p)"
    ),
    (
      "FileSystem.live",
      "live",
      "orca.fixture",
      "def f(): orca.effect.FileSystem = orca.effect.FileSystem.live"
    ),
    (
      "Processes.live",
      "live",
      "orca.fixture",
      "def f(): orca.effect.Processes = orca.effect.Processes.live"
    ),
    (
      "Network.live",
      "live",
      "orca.fixture",
      "def f(): orca.effect.Network = orca.effect.Network.live"
    ),
    (
      "Clock.live",
      "live",
      "orca.fixture",
      "def f(): orca.effect.Clock = orca.effect.Clock.live"
    ),
    (
      "Random.live",
      "live",
      "orca.fixture",
      "def f(): orca.effect.Random = orca.effect.Random.live"
    ),
    (
      "Terminal.live",
      "live",
      "orca.fixture",
      "def f(): orca.effect.Terminal = orca.effect.Terminal.live"
    ),
    (
      "Host.live",
      "live",
      "orca.fixture",
      "def f(): orca.effect.Host = orca.effect.Host.live"
    ),
    (
      "the terminal probe",
      "TtyProbe",
      "orca.fixture",
      "def f(): Boolean = orca.effect.TtyProbe.stdin()"
    ),
    (
      "an ambient effect passed through an inline facade",
      "read",
      "orca.fixture",
      "def f(p: os.Path): String = orca.concurrency.supervised(os.read(p))"
    )
  )

  unreachable.foreach: (what, symbol, pkg, code) =>
    test(s"NEGATIVE: safe code cannot reference $what"):
      val errors = Dotc.errorsOf(fixtureIn(pkg, code))
      assert(
        errors.exists(e => e.contains("from safe code") && e.contains(symbol)),
        s"expected a safe-mode rejection naming $symbol, got: $errors"
      )

  test("NEGATIVE: a Ref update cannot capture a capability"):
    val errors = Dotc.errorsOf(
      safeFixture(
        """import orca.concurrency.Ref
          |import orca.effect.FileSystem
          |def f(r: Ref[Int], p: os.Path)(using fs: FileSystem): Unit =
          |  r.update(n => if fs.isFile(p) then n + 1 else n)
          |""".stripMargin
      )
    )
    assert(
      errors.exists(
        _.contains("capability `fs` cannot flow into capture set {}")
      ),
      s"expected the capture of fs rejected, got: $errors"
    )

  test("NEGATIVE: an MCP tool whose handler captures a capability is not pure"):
    val errors = Dotc.errorsOf(
      safeFixture(
        """import orca.effect.FileSystem
          |import orca.json.JsonData
          |import orca.mcp
          |case class In(path: String) derives JsonData
          |def mk(using fs: FileSystem): mcp.Tool[In] =
          |  mcp.tool[In]("t", "d")(in => mcp.text(fs.toString))
          |""".stripMargin
      )
    )
    assert(
      errors.exists(
        _.contains("capability `fs` cannot flow into capture set {}")
      ),
      s"expected the capture of fs rejected, got: $errors"
    )

  private val sizer =
    """import orca.concurrency.{ActorRef, given}
      |import orca.effect.FileSystem
      |import ox.Ox
      |class Sizer(p: os.Path, files: FileSystem):
      |  def size(): Int = if files.isFile(p) then 1 else 0
      |""".stripMargin

  test("NEGATIVE: an actor whose logic captures a capability is not pure"):
    val errors = Dotc.errorsOf(
      safeFixture(
        sizer +
          """def mk(p: os.Path)(using ox: Ox, fs: FileSystem): ActorRef[Sizer] =
            |  orca.concurrency.actor(Sizer(p, fs))
            |""".stripMargin
      )
    )
    assert(
      errors.exists(
        _.contains("capability `fs` cannot flow into capture set {}")
      ),
      s"expected the capture of fs rejected, got: $errors"
    )

  test("NEGATIVE: an actor's ask cannot return its logic as pure"):
    val errors = Dotc.errorsOf(
      safeFixture(
        sizer +
          """def mk(p: os.Path)(using ox: Ox, fs: FileSystem): Sizer =
            |  orca.concurrency.actor(Sizer(p, fs)).ask(s => s)
            |""".stripMargin
      )
    )
    assert(
      errors.exists(
        _.contains("capability `fs` cannot flow into capture set {}")
      ),
      s"expected the capture of fs rejected, got: $errors"
    )

  test("POSITIVE: safe code uses effects through capabilities"):
    val errors = Dotc.errorsOf(
      safeFixture(
        """import orca.effect.*
          |import orca.concurrency.supervised
          |import orca.prelude.{*, given}
          |def head(cwd: os.Path)(using procs: Processes): String =
          |  procs.call(Seq("git", "rev-parse", "HEAD"), cwd).stdout
          |def log(cwd: os.Path)(using procs: Processes): String =
          |  procs.callCapped(Seq("git", "log"), 1024, cwd).out
          |def firstLine(cwd: os.Path)(using procs: Processes): Option[String] =
          |  val p = procs.spawnPiped(Seq("echo", "hi"), cwd)
          |  try p.stdoutLines.nextOption()
          |  finally p.destroyForciblyTree()
          |def size(p: os.Path)(using fs: FileSystem): Int =
          |  if fs.isFile(p) then fs.read(p).length else 0
          |def rewrite(dir: os.Path)(using fs: FileSystem): List[os.Path] =
          |  fs.writeOver(dir / "a.txt", "x")
          |  fs.files(dir, _ => true).map(fs.realPath)
          |def serve()(using net: Network): Int = supervised:
          |  net.serveLocal(Nil, 1.second)
          |def status(base: String)(using net: Network): Int = supervised:
          |  net.httpClient(base, "u", "p").get("/", 1.second).status
          |def elapsed()(using clock: Clock): Long =
          |  val start = clock.nanoTime()
          |  clock.sleep(1.millis)
          |  clock.nanoTime() - start
          |def id()(using random: Random): String = random.uuid()
          |def answer()(using terminal: Terminal): Option[String] =
          |  if terminal.isInteractive() then terminal.ask("? ") else None
          |def viaHost(p: os.Path)(using Host): (Int, Long, String) =
          |  (size(p), elapsed(), id())
          |def handlesViaHost(cwd: os.Path, base: String)(using h: Host): (Option[String], Int) =
          |  val p = h.procs.spawnPiped(Seq("echo", "hi"), cwd)
          |  val line = try p.stdoutLines.nextOption() finally p.destroyForciblyTree()
          |  (line, supervised(h.net.httpClient(base, "u", "p").get("/", 1.second).status))
          |""".stripMargin
      )
    )
    assert(errors.isEmpty, s"expected no errors, got: $errors")

  test("POSITIVE: safe code uses the facades"):
    val errors = Dotc.errorsOf(
      safeFixture(
        """import orca.json.{JsonCodec, JsonData, given}
          |import orca.logging.Logger
          |import orca.concurrency.{*, given}
          |import orca.prelude.{*, given}
          |
          |case class Wire(n: Int, tags: List[String]) derives JsonCodec
          |enum Shape:
          |  case Dot
          |  case Line(length: Int)
          |given JsonCodec[Shape] =
          |  JsonCodec.derived(using JsonCodec.config.withDiscriminatorFieldName(None))
          |
          |case class Inner(name: String) derives JsonData
          |case class Outer(inner: Inner, kind: Kind) derives JsonData
          |enum Kind derives JsonData:
          |  case A, B
          |enum Event derives JsonData:
          |  case Start
          |  case Stop(code: Int)
          |
          |private val log = Logger("fixture")
          |
          |def child(base: os.Path): os.Path = base / "a" / up / "b"
          |def parsed(s: String): Either[String, Int] =
          |  either:
          |    val n = s.toIntOption.toRight("not a number").ok()
          |    n.pipe(_ + 1).tap(v => log.debug(s"parsed $v"))
          |def guarded(f: () -> Int): Int =
          |  try f()
          |  catch case NonFatal(_) => 0
          |def concurrent(): Int = supervised:
          |  val a = fork(1)
          |  forkDiscard(a.join())
          |  a.join()
          |def caught(s: String): Either[Throwable, Int] = s.toInt.catching[Throwable]
          |def poll()(using clock: orca.effect.Clock): Nothing =
          |  forever(clock.sleep(1.millis))
          |class Sizer(p: os.Path, files: orca.effect.FileSystem):
          |  def size(): Int = if files.isFile(p) then 1 else 0
          |class Holder(sizer: ActorRef[Sizer]^):
          |  def size(): Int = sizer.ask(_.size())
          |def sized(p: os.Path)(using scope: ox.Ox, fs: orca.effect.FileSystem): Holder^{fs} =
          |  val sizer = actor(Sizer(p, fs))
          |  sizer.tell(s => s.size().discard)
          |  Holder(sizer)
          |""".stripMargin
      )
    )
    assert(errors.isEmpty, s"expected no errors, got: $errors")
