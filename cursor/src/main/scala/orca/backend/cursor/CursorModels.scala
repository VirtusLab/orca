package orca.backend.cursor

import orca.agents.Model

/** Cursor model ids, passed to `cursor-agent --model` unchanged. */
private[cursor] object CursorModels:
  val Composer: Model = Model("composer-2.5")
