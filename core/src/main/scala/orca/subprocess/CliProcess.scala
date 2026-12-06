package orca.subprocess

import orca.effect.Processes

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
  * backend sends its one message and closes stdin straight away. EOF is never
  * needed to get output; what it does differs per CLI:
  *   - `claude --print --input-format stream-json` answers a turn with stdin
  *     open (measured, claude 2.1.220) and exits on the close;
  *   - codex `exec --json` and gemini read the prompt from argv, so the close
  *     only stops them waiting on a stream they never read (ADR 0007);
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
