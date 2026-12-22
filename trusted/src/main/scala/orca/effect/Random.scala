package orca.effect

import language.experimental.captureChecking

import caps.assumeSafe

import scala.annotation.implicitNotFound

/** Authority to draw random values. */
@assumeSafe
@implicitNotFound(
  "No Random in scope: declare `(using Random)`, or `(using Host)` in flow code"
)
final class Random private (drawUuid: () -> String)
    extends caps.SharedCapability:
  /** A random UUID's string form. */
  def uuid(): String = drawUuid()

object Random:
  @assumeSafe
  given fromHost(using h: Host): (Random^{h}) = h.random

  /** For wiring and tests only; safe code cannot call it. */
  private[orca] def live: Random =
    new Random(() => java.util.UUID.randomUUID().toString)

  /** For tests only: [[uuid]] answers with `drawUuid`. */
  private[orca] def scripted(drawUuid: () -> String): Random =
    new Random(drawUuid)
