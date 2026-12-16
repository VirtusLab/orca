package orca.subprocess

import orca.effect.Processes
import org.slf4j.LoggerFactory
import ox.{abandonOnInterruptReads, discard, raceResult, sleep}

import java.io.{BufferedReader, InputStream, InputStreamReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.given

trait CliProcess:
  def sendSigInt()(using Processes): Unit
  def isAlive(using Processes): Boolean
  def waitForExit()(using Processes): Int

  /** Forcibly terminate this process (SIGKILL for the OS-backed process; close
    * the pipes for fakes), the backstop after a graceful `sendSigInt` so a
    * reader blocked on stdout always unblocks. Must tolerate calls from any
    * thread and more than once; on the normal path the process has already
    * exited, making this a no-op.
    */
  def destroyForcibly()(using Processes): Unit

  /** Forcibly terminate this process AND every descendant still reachable from
    * it — the teardown every caller driving a real, spawned process wants. A
    * surviving descendant keeps running after the turn that started it, free to
    * hold a build lock or write into the working tree the flow is about to
    * commit. A descendant that detached itself into its own session is out of
    * reach — see the OS-backed implementation.
    *
    * Defaults to just this process, which is what fakes with no real children
    * want. Same call-anywhere / idempotent contract as [[destroyForcibly]].
    */
  def destroyForciblyTree()(using Processes): Unit = destroyForcibly()

/** A spawned process whose stdin / stdout / stderr are connected to pipes the
  * caller controls. The backend writes input via `writeLine` and consumes
  * responses from `stdoutLines`; `closeStdin` signals end-of-input. Each
  * backend sends its one message and closes stdin straight away. The role of
  * closing stdin differs per CLI:
  *   - `claude --print --input-format stream-json` answers a turn with stdin
  *     open (measured, claude 2.1.220) and exits on the close;
  *   - codex `exec --json` reads the prompt from stdin, and needs the close to
  *     see its end (ADR 0007);
  *   - gemini reads the prompt from argv, so the close only stops it waiting on
  *     a stream it never reads;
  *   - opencode's `serve` is a long-lived server, ended by a kill.
  *
  * Reads on `stdoutLines` / `stderrLines` block until a line is available or
  * the stream closes. A stream also ends shortly after the process exits, even
  * if a descendant that inherited the pipe still holds it open — so the process
  * must outlive its output (a launcher waits for, or `exec`s, the real CLI).
  * Each iterator must be consumed by a single thread; pending-line buffering is
  * not thread-safe across readers. Implementations memoise the iterator so
  * repeated accesses return the same stream.
  */
trait PipedCliProcess extends CliProcess:

  /** Write one line to the child's stdin and flush it. Throws
    * `java.io.IOException` when called after [[closeStdin]]. The flush is part
    * of the contract so that a write to a closed pipe fails here instead of
    * sitting in a buffer.
    */
  def writeLine(line: String)(using Processes): Unit
  def closeStdin()(using Processes): Unit
  def stdoutLines(using Processes): Iterator[String]
  def stderrLines(using Processes): Iterator[String]

  /** Non-blocking exit probe: `None` while running, `Some(code)` once exited.
    * The reader fork uses this to tell a clean EOF from a crash.
    */
  def tryExitCode(using Processes): Option[Int]

  /** Live processes, other than this JVM, carrying the [[EnvCookie]] put in
    * this process's environment at spawn — including ones that detached from
    * its tree. Empty where the platform cannot be scanned (anything but Linux),
    * and where there is no OS process (test fakes). Abstract so that anything
    * really spawning answers it: a default would make "didn't think about it"
    * and "no process" the same answer.
    */
  def survivors()(using Processes): List[ProcessHandle]

/** Takes the cookie unwrapped: a process orca actually spawned always carries
  * one, so it cannot be constructed without it.
  */
private[subprocess] final class OsPipedSubProcess private (
    sub: os.SubProcess,
    cookie: EnvCookie
) extends PipedCliProcess:

  def survivors()(using Processes): List[ProcessHandle] =
    CookieScan.carrying(cookie)

  // Memoised so repeated calls return the same iterator, avoiding a second
  // `BufferedReader` leak against the pipe.
  private lazy val stdoutIterator: Iterator[String] =
    linesOf(sub.wrapped.getInputStream)
  private lazy val stderrIterator: Iterator[String] =
    linesOf(sub.wrapped.getErrorStream)

  /** Lines of `pipe`, ending at EOF or once the process has exited and no line
    * arrives within [[OsPipedSubProcess.OrphanedPipeGrace]].
    *
    * Everything the process wrote is in the pipe buffer by the time it exits,
    * so a read still blocked after the grace waits only on a descendant that
    * inherited the pipe and outlived the process. That descendant keeps
    * running, and so does the pipe's detached reader thread: blocked in the
    * read until the descendant exits or writes, and parked for good if it
    * writes. An unterminated last line is dropped in that case.
    */
  private def linesOf(pipe: InputStream): Iterator[String] =
    val reader = BufferedReader(
      InputStreamReader(abandonOnInterruptReads(pipe), UTF_8)
    )
    // `raceResult`, so a failed read surfaces at once. Not `reader.lines()`: its
    // iterator reads again on each `hasNext` after the end.
    Iterator
      .continually(raceResult(reader.readLine(), endOfOutput()))
      .takeWhile(_ != null)

  /** `null`, as `readLine` at EOF, once the process has exited and the grace
    * has passed.
    */
  private def endOfOutput(): String =
    sub.wrapped.waitFor().discard
    sleep(OsPipedSubProcess.OrphanedPipeGrace)
    null

  /** Descendants that were alive when the root was signalled. Signalling the
    * root can make it exit, at which point its children are reparented to init
    * and drop out of the root's `descendants()` walk — so a later tree kill
    * would silently miss exactly the processes it exists to reap. Killing a
    * remembered `ProcessHandle` cannot hit an unrelated process that recycled
    * the pid: the JDK signals only if the pid still has the start time the
    * handle was taken with.
    *
    * The snapshot only ever fills when orca signals a root that is still alive
    * — a turn that settles, or a cancel. A root that exited on its own (an
    * agent crash, a clean exit with no terminal message) was never signalled,
    * so nothing was recorded and its descendants survive.
    */
  private val signalledDescendants: AtomicReference[List[ProcessHandle]] =
    new AtomicReference(Nil)

  // Signals the root PID only, deliberately: a spawned child inherits the JVM's
  // process group (`ProcessBuilder` does not setsid), so `kill -INT -<pgid>`
  // would signal orca itself. Descendants are covered by `destroyForciblyTree`,
  // which walks parent→child links instead of the group.
  def sendSigInt()(using Processes): Unit =
    // Walked outside the CAS: `updateAndGet` may retry its function, and an OS
    // process walk is neither cheap nor idempotent enough to re-run.
    val toRemember = liveDescendants()
    signalledDescendants
      .updateAndGet(prev => (prev ++ toRemember).distinct)
      .discard
    // Narrows (does not close) the window where the pid has been recycled by an
    // unrelated process — unlike the ProcessHandle path, a shelled-out `kill`
    // has no start-time check to protect it. SIGINT rather than
    // `ProcessHandle.destroy`'s SIGTERM because that is the signal agent CLIs
    // treat as "user interrupted me".
    if sub.isAlive() then
      QuietProc.call(Seq("kill", "-INT", sub.wrapped.pid.toString)).discard

  def isAlive(using Processes): Boolean = sub.isAlive()

  def destroyForcibly()(using Processes): Unit =
    val _ = sub.wrapped.destroyForcibly()

  override def destroyForciblyTree()(using Processes): Unit =
    // Remembered handles are re-expanded rather than killed flat: by now the
    // root is usually gone, so they are the only reachable branch of the tree,
    // and each may have spawned children since the snapshot was taken.
    // Reachability is best-effort throughout — a process that detached itself
    // (`nohup … &`, `setsid`) appears in neither the walk nor the snapshot. A
    // process group established here would not extend to it either: every agent
    // CLI runs its tool calls in a session of their own, so orca's group never
    // contains them (measured: a claude bash tool call's session id is its own
    // pid). Reaching a detached process needs a marker it carries — e.g. a
    // per-turn cookie injected into the environment and swept at teardown — or
    // an OS-level container such as a cgroup scope.
    val remembered =
      signalledDescendants.get().flatMap(h => h +: descendantsOf(h))
    (liveDescendants() ++ remembered).foreach(_.destroyForcibly().discard)
    sub.wrapped.toHandle.destroyForcibly().discard

  private def liveDescendants(): List[ProcessHandle] =
    descendantsOf(sub.wrapped.toHandle)

  private def descendantsOf(handle: ProcessHandle): List[ProcessHandle] =
    handle.descendants().iterator().asScala.toList

  def waitForExit()(using Processes): Int =
    val _ = sub.join()
    sub.exitCode()

  def writeLine(line: String)(using Processes): Unit =
    sub.stdin.writeLine(line)
    sub.stdin.flush()

  def closeStdin()(using Processes): Unit = sub.stdin.close()

  def stdoutLines(using Processes): Iterator[String] = stdoutIterator

  def stderrLines(using Processes): Iterator[String] = stderrIterator

  def tryExitCode(using Processes): Option[Int] =
    if sub.isAlive() then None else Some(sub.exitCode())

private[orca] object OsPipedSubProcess:

  private val log = LoggerFactory.getLogger("orca.proc")

  /** Starts `args` with all three stdio streams piped and a fresh [[EnvCookie]]
    * added to its environment.
    */
  def spawn(
      args: Seq[String],
      env: Map[String, String],
      cwd: os.Path
  ): PipedCliProcess =
    log.debug("spawn: {} (cwd={})", args.mkString(" "), cwd)
    // os-lib applies `env` on top of the inherited environment (replacing it
    // only with `propagateEnv = false`), so this adds one variable and changes
    // nothing else the CLI sees.
    val cookie = EnvCookie.mint()
    val sub = Spawn(
      args,
      cwd = cwd,
      env = env + (EnvCookie.VarName -> cookie.value),
      stdin = os.Pipe,
      stdout = os.Pipe,
      stderr = os.Pipe
    )
    new OsPipedSubProcess(sub, cookie)

  /** How long a pipe may stay silent after the process exited before its stream
    * ends.
    */
  val OrphanedPipeGrace: FiniteDuration = 1.second
