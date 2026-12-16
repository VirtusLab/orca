package orca.subprocess

import orca.effect.Processes
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.{
  AtomicBoolean,
  AtomicInteger,
  AtomicReference
}

/** Test double for `PipedCliProcess`. Tests push stdout lines via
  * `enqueueStdout` and read what the subject wrote to stdin via `writes`. Both
  * queues are thread-safe, so a test can drive the subject from one thread
  * while asserting on another.
  *
  * `stdoutLines` blocks on read like the real piped process; call
  * `closeStdout()` to signal EOF.
  */
class FakePipedCliProcess(
    initiallyAlive: Boolean = true
) extends PipedCliProcess:

  private val alive = new AtomicBoolean(initiallyAlive)
  private val sigintCount = new AtomicInteger(0)
  private val stdinLines: AtomicReference[List[String]] =
    new AtomicReference(Nil)
  private val stdoutQueue = new LinkedBlockingQueue[Option[String]]()
  private val stderrQueue = new LinkedBlockingQueue[Option[String]]()
  private val stdinClosed = new AtomicBoolean(false)

  def sendSigInt()(using Processes): Unit =
    val _ = sigintCount.incrementAndGet()
    alive.set(false)
    closeStdout()
    closeStderr()

  def isAlive(using Processes): Boolean = alive.get()

  /** Forcible kill: close both streams so a reader blocked on `stdoutLines` /
    * `stderrLines` unblocks, mirroring the real process's pipes closing. Unlike
    * `sendSigInt`, does not bump `sigIntCount`. Idempotent — a repeated EOF
    * sentinel is ignored by the single-consumer iterator.
    */
  def destroyForcibly()(using Processes): Unit =
    alive.set(false)
    closeStdout()
    closeStderr()

  def waitForExit()(using Processes): Int = 0

  def tryExitCode(using Processes): Option[Int] =
    if alive.get() then None else Some(0)

  /** No OS process, so nothing to sweep for — and a cookie here would make
    * every fake-driven turn pay for a real `/proc` scan.
    */
  def survivors()(using Processes): List[ProcessHandle] = Nil

  // The OS-backed process throws from the flush that follows every write, so
  // the fake rejects a late write too.
  def writeLine(line: String)(using Processes): Unit =
    if stdinClosed.get() then throw new java.io.IOException("Stream Closed")
    val _ = stdinLines.updateAndGet(ls => line :: ls)

  def closeStdin()(using Processes): Unit = stdinClosed.set(true)

  def stdoutLines(using Processes): Iterator[String] = blockingIterator(
    stdoutQueue
  )

  def stderrLines(using Processes): Iterator[String] = blockingIterator(
    stderrQueue
  )

  // --- Test-only controls ---

  /** Push a line that the next call to `stdoutLines.next()` will receive. */
  def enqueueStdout(line: String): Unit =
    val _ = stdoutQueue.offer(Some(line))

  def enqueueStderr(line: String): Unit =
    val _ = stderrQueue.offer(Some(line))

  /** Signal EOF to anyone iterating `stdoutLines`. */
  def closeStdout(): Unit =
    val _ = stdoutQueue.offer(None)

  def closeStderr(): Unit =
    val _ = stderrQueue.offer(None)

  /** Lines written to stdin, in write order. */
  def writes: List[String] = stdinLines.get().reverse

  def sigIntCount: Int = sigintCount.get()

  def isStdinClosed: Boolean = stdinClosed.get()

  private def blockingIterator(
      q: LinkedBlockingQueue[Option[String]]
  ): Iterator[String] =
    new Iterator[String]:
      private val next0 = new AtomicReference[Option[String]](null)

      def hasNext: Boolean =
        if next0.get() == null then
          // `take()` blocks until something lands; None means EOF.
          next0.set(q.take())
        next0.get().isDefined

      def next(): String =
        if !hasNext then throw new NoSuchElementException("stream closed")
        val value = next0.get().get
        next0.set(null)
        value
