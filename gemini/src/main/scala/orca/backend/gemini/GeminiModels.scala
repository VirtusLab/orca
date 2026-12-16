package orca.backend.gemini

import orca.agents.Model

/** The Gemini model tiers orca pins by name. */
private[gemini] object GeminiModels:

  /** The strong default model that bare `gemini` pins; `flash` opts down.
    * Gemini 4 drops the Pro/Flash names: this is the tier Google calls its
    * strongest reasoning model.
    */
  val Pro: Model = Model("gemini-4-carbon")

  /** The cheap-and-fast tier. Newer `gemini` CLI versions may rename the id —
    * callers override via `withModel`.
    */
  val Flash: Model = Model("gemini-4-hydrogen")
