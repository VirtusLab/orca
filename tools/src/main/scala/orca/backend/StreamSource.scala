package orca.backend

import orca.effect.Host
import orca.subprocess.PipedCliProcess
import orca.safe.prelude.discard

/** The line-oriented source a [[orca.backend.DecodedTurn]] drives: a primary
  * line stream, an optional secondary diagnostic stream, a way to stop it, and
  * a terminal status — so one reader serves both a subprocess
  * ([[StreamSource.fromProcess]]) and any other line producer (the OpenCode
  * `GET /event` SSE connection).
  *
  * Thread-safety: [[lines]] and [[errorLines]] are each single-consumer (one
  * reader thread per stream). [[interrupt]] must tolerate calls from any
  * thread, concurrent with iteration and more than once. [[tryExitCode]] is
  * read only after [[lines]] ends.
  */
private[backend] trait StreamSource:
  /** Primary lines in arrival order; the iterator ends when the source closes
    * (process EOF, or the connection closing). Blocks on `next()`.
    */
  def lines(using Host): Iterator[String]

  /** Secondary diagnostic lines (a subprocess's stderr). Empty for sources
    * without a separate diagnostic channel.
    */
  def errorLines(using Host): Iterator[String]

  /** Stop the source — SIGINT a subprocess, or close a connection. Must make
    * [[lines]] terminate; safe to call more than once. Termination may be a
    * clean EOF (`hasNext` → false) or a thrown read on the next advance (e.g. a
    * closed HTTP stream) — the reader treats either as end-of-stream.
    */
  def interrupt()(using Host): Unit

  /** Guaranteed backstop after [[interrupt]]: SIGKILL the subprocess and every
    * descendant it left running / close the connection, so [[lines]] always
    * terminates even if the graceful interrupt didn't take. Default delegates
    * to [[interrupt]] (sufficient for sources whose interrupt already
    * hard-closes); the subprocess source overrides it. Must tolerate calls from
    * any thread and more than once.
    */
  def destroyForcibly()(using Host): Unit = interrupt()

  /** Blocks until the producer has stopped after [[interrupt]]: a subprocess
    * has exited. Default returns at once, for sources whose interrupt already
    * closed them.
    */
  def awaitStopped()(using Host): Unit = ()

  /** Terminal status once [[lines]] has ended: `Some(0)` clean, `Some(n)`
    * non-zero failure, `None` unknown/aborted. A subprocess reports its exit
    * code; a stream that merely closed reports `Some(0)` (a clean end with no
    * further output).
    */
  def tryExitCode(using Host): Option[Int]

private[backend] object StreamSource:
  /** Adapt a spawned subprocess: stdout/stderr lines, SIGINT, and exit code. */
  def fromProcess(process: PipedCliProcess): StreamSource =
    new StreamSource:
      def lines(using Host): Iterator[String] = process.stdoutLines
      def errorLines(using Host): Iterator[String] = process.stderrLines
      def interrupt()(using Host): Unit = process.sendSigInt()
      override def awaitStopped()(using Host): Unit =
        process.waitForExit().discard
      // Tree, not PID: a coding-agent CLI spawns its own children (shell tool
      // calls, MCP servers, a build it backgrounded). A root-only kill would orphan that work into the next
      // stage. Work the agent deliberately detached stays out of reach either
      // way.
      override def destroyForcibly()(using Host): Unit =
        process.destroyForciblyTree()
      def tryExitCode(using Host): Option[Int] = process.tryExitCode
