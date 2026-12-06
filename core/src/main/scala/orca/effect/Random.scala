package orca.effect

import language.experimental.captureChecking

import caps.assumeSafe

import scala.annotation.implicitNotFound

/** Authority to draw random values. */
@assumeSafe
@implicitNotFound(
  "No Random in scope: declare `(using Random)`, or `(using Host)` in flow code"
)
final class Random private () extends caps.SharedCapability:
  /** A random UUID's string form. */
  def uuid(): String = java.util.UUID.randomUUID().toString

object Random:
  @assumeSafe
  given fromHost(using h: Host): (Random^{h}) = h.random

  /** For wiring and tests only: safe code cannot call this. */
  private[orca] def ambient: Random = new Random()
