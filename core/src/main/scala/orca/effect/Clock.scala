package orca.effect

import language.experimental.captureChecking

import caps.assumeSafe
import ox.resilience.RetryConfig

import java.time.Instant
import scala.annotation.implicitNotFound
import scala.concurrent.duration.FiniteDuration

/** Authority to read the time and to wait. */
@assumeSafe
@implicitNotFound(
  "No Clock in scope: declare `(using Clock)`, or `(using Host)` in flow code"
)
final class Clock private (currentTime: () -> Instant)
    extends caps.SharedCapability:
  def now(): Instant = currentTime()

  /** `System.nanoTime`: monotonic, for measuring elapsed time. */
  def nanoTime(): Long = System.nanoTime()

  def sleep(howLong: FiniteDuration): Unit = ox.sleep(howLong)

  /** Sleeps between tries, hence on `Clock`. */
  def retry[T](config: RetryConfig[Throwable, T])(operation: => T): T =
    ox.resilience.retry(config)(operation)

object Clock:
  @assumeSafe
  given fromHost(using h: Host): (Clock^{h}) = h.clock

  /** For wiring and tests only: safe code cannot call this. */
  private[orca] def ambient: Clock = new Clock(() => Instant.now())

  /** A clock whose [[Clock.now]] is always `at`, for tests. It sleeps and
    * measures elapsed time for real.
    */
  private[orca] def fixed(at: Instant): Clock = new Clock(() => at)
