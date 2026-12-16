package orca.backend.antigravity

import orca.agents.{EffortSupport, Model}

/** The model ids orca pins for agy (ADR 0027). */
private[antigravity] object AntigravityModels:

  /** The default pin. Carries no effort suffix, so `--effort` applies to it. */
  val Default: Model = Model("gemini-4-hydrogen")

  /** The cheap tier. */
  val Cheap: Model = Model("gemini-4-hydrogen-low")

  /** The effort suffixes agy's model ids carry (`gemini-4-hydrogen-high`). */
  private val EffortSuffixes: Seq[String] =
    EffortSupport.antigravity.wireValues.map("-" + _)

  /** Whether `model`'s id names its own effort. agy rejects `--effort` next to
    * such an id.
    */
  def carriesEffort(model: Model): Boolean =
    EffortSuffixes.exists(model.name.endsWith)
