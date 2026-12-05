package orca.backend.opencode

import orca.OrcaFlowException
import orca.effect.{Clock, Network, Processes, Random}
import orca.events.OrcaListener
import orca.subprocess.{CliRunner, PipedCliProcess}
import orca.backend.EnvCookieSweep
import orca.safe.Logger
import orca.concurrency.{
  bufferedChannel,
  fork,
  forkDiscard,
  forkUnsupervised,
  forever,
  releaseAfterScope,
  rendezvousChannel,
  supervised
}
import orca.safe.prelude.{NonFatal, catching, orThrow}
import ox.{Fork, Ox, ResourceScope}
import ox.channels.{Sink, Source}

/** An attempt's shared `opencode serve` process (ADR 0014). The process, its
  * output drains and its HTTP client live in one daemon fork of the scope that
  * built the server (see [[OpencodeServer.apply]]).
  *
  * A random `OPENCODE_SERVER_PASSWORD` keeps the bound localhost port closed to
  * other processes; `--pure` is not passed so the server inherits the user's
  * configured providers.
  *
  * The process is per-run and ephemeral, but opencode's session storage is not:
  * it persists sessions to a global on-disk store shared by every `opencode
  * serve` on the machine, so a fresh process resumes a session minted by a
  * prior one. Sessions are thus durable
  * ([[orca.backend.SessionSupport.durable]]) across a restart;
  * [[OpencodeBackend.probeSession]] just forces a fresh spawn to see it.
  */
private[opencode] final class OpencodeServer private (
    requests: Sink[OpencodeServer.ReplyTo]
) extends OpencodeServerHandle:

  /** The HTTP/SSE client against the running server, starting it on the first
    * call. A failed start is rethrown here and retried on the next call. Throws
    * `ChannelClosedException` once the owning scope has ended.
    */
  def http(): OpencodeHttp =
    val replyTo = bufferedChannel[Either[Throwable, OpencodeHttp]](1)
    requests.send(replyTo)
    replyTo.receive().orThrow

private[opencode] object OpencodeServer:

  /** Where the server answers one [[OpencodeServer.http]] call. */
  private type ReplyTo = Sink[Either[Throwable, OpencodeHttp]]

  private val log = Logger("orca.backend.opencode.OpencodeServer")

  private val ListeningLine = """listening on (https?://\S+)""".r

  /** Cap on stderr lines kept for a start-failure message. */
  private val MaxErrTailLines = 50

  /** A server owned by the current scope: the process is spawned on the first
    * [[OpencodeServer.http]] call, so a backend wired but never used spawns
    * nothing, and is destroyed when the scope ends. Work the process detached
    * and left running is then reported to `events`, which may no longer reach a
    * closed terminal. `httpFor(baseUrl, password)` builds the client in the
    * server's own scope, which releases it.
    */
  def apply(
      cli: CliRunner,
      workDir: os.Path,
      events: OrcaListener,
      launcher: OpencodeLauncher = OpencodeLauncher.default,
      httpFor: (String, String) => (
          ResourceScope,
          Clock,
          Network
      ) ?=> OpencodeHttp
  )(using Ox, Clock, Network, Processes, Random): OpencodeServer =
    val requests = rendezvousChannel[ReplyTo]
    val owner = new ServerOwner(cli, workDir, events, launcher, httpFor)
    forkDiscard:
      // `error`, not `done`: it also fails sends already waiting.
      try owner.serve(requests)
      finally requests.error(OrcaFlowException("opencode server has stopped"))
    new OpencodeServer(requests)

  /** The base URL from a serve startup line (`opencode server listening on
    * http://127.0.0.1:4096`), or `None`.
    */
  def parseBaseUrl(line: String): Option[String] =
    ListeningLine.findFirstMatchIn(line).map(_.group(1))

  /** Runs one server at a time for the requests it receives. */
  private class ServerOwner(
      cli: CliRunner,
      workDir: os.Path,
      events: OrcaListener,
      launcher: OpencodeLauncher,
      httpFor: (String, String) => (
          ResourceScope,
          Clock,
          Network
      ) ?=> OpencodeHttp
  ):

    /** Nothing is spawned until the first request. A start that fails answers
      * that request only, so the next one starts afresh.
      */
    def serve(
        requests: Source[ReplyTo]
    )(using Clock, Network, Processes, Random): Nothing =
      forever:
        val firstReplyTo = requests.receive()
        supervised(runServer(firstReplyTo, requests))

    private def runServer(
        firstReplyTo: ReplyTo,
        requests: Source[ReplyTo]
    )(using Ox, Clock, Network, Processes, Random): Unit =
      val password = summon[Random].uuid()
      spawn(password).catching[Throwable] match
        case Left(e)        => firstReplyTo.send(Left(e))
        case Right(process) =>
          releaseAfterScope(EnvCookieSweep.afterScope(process, events))
          // Destroying the process here, before the scope joins the drains,
          // ends their pipe reads. Tree-destroy, as a launch wrapper (ollama)
          // forks the real serve.
          try
            val started = connect(process, password).catching[Throwable]
            firstReplyTo.send(started)
            started.foreach: client =>
              forever(requests.receive().send(Right(client)))
          finally process.destroyForciblyTree()

    private def spawn(password: String)(using Processes): PipedCliProcess =
      cli.spawnPiped(
        OpencodeArgs.serve(launcher),
        env = Map("OPENCODE_SERVER_PASSWORD" -> password),
        cwd = workDir
      )

    /** Waits for the server to bind and returns a client for it, keeping its
      * output drained for the rest of the scope.
      */
    private def connect(process: PipedCliProcess, password: String)(using
        Ox,
        Clock,
        Network,
        Processes
    ): OpencodeHttp =
      process.closeStdin()
      val errTail = fork(stderrTail(process))
      val out = process.stdoutLines
      // Read in a fork, so a scope ending mid-startup interrupts the join and
      // reaches the process destroy; unsupervised, so a read failure is thrown
      // by the join rather than failing the scope. serve prints "listening on
      // …" within ~1s of binding; a serve that exits without it surfaces as EOF.
      val baseUrl = forkUnsupervised(out.flatMap(parseBaseUrl).nextOption())
        .join()
        .getOrElse(failedToStart(process, errTail))
      log.debug(s"opencode server started, listening on $baseUrl")
      // Resumes the same iterator past the bind line, so the server's log
      // output can't back-fill the pipe and stall it.
      forkDiscard:
        try out.foreach(_ => ())
        catch case NonFatal(e) => log.debug("opencode stdout drain ended", e)
      httpFor(baseUrl, password)

    /** Drains stderr so a chatty launcher can't fill the pipe, returning the
      * last lines for a start-failure message.
      */
    private def stderrTail(process: PipedCliProcess)(using
        Processes
    ): Vector[String] =
      try
        process.stderrLines.foldLeft(Vector.empty[String]): (tail, line) =>
          log.debug(s"opencode serve stderr: $line")
          (tail :+ line).takeRight(MaxErrTailLines)
      catch
        case NonFatal(e) =>
          log.debug("opencode stderr drain ended", e)
          Vector.empty

    // stdout closed with no listening line: the launcher or serve exited.
    // Destroy first so the stderr read EOFs and the join can't hang.
    private def failedToStart(
        process: PipedCliProcess,
        errTail: Fork[Vector[String]]
    )(using Processes): Nothing =
      process.destroyForciblyTree()
      val tail = errTail.join().mkString("\n")
      throw OrcaFlowException(
        "opencode serve did not start" +
          (if tail.nonEmpty then s":\n$tail"
           else " and produced no error output")
      )
