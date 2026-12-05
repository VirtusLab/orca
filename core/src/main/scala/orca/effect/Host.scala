package orca.effect

import language.experimental.captureChecking

import caps.assumeSafe

import scala.annotation.implicitNotFound

/** Every capability, for flow code and code that runs an agent. Each
  * capability's companion derives it from a `Host` in scope, so a `(using
  * Host)` method can call one that takes `(using FileSystem)`.
  */
@assumeSafe
@implicitNotFound(
  "No Host in scope: flow code has one inside a `flow(...)` body; a helper declares `(using Host)`"
)
final class Host private (
    val fs: FileSystem,
    val procs: Processes,
    val net: Network,
    val clock: Clock,
    val random: Random,
    val terminal: Terminal
) extends caps.SharedCapability

object Host:
  /** For wiring and tests only: safe code cannot call this. */
  private[orca] def ambient: Host = ambient(Terminal.ambient)

  /** [[ambient]], asking the user through `terminal`. */
  private[orca] def ambient(terminal: Terminal): Host =
    new Host(
      FileSystem.ambient,
      Processes.ambient,
      Network.ambient,
      Clock.ambient,
      Random.ambient,
      terminal
    )
