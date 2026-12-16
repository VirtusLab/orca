package orca.backend

import orca.OrcaFlowException
import orca.effect.{Clock, Processes}
import orca.events.OrcaListener
import orca.concurrency.releaseAfterScope
import orca.subprocess.PipedCliProcess
import ox.ResourceScope

/** Spawns one turn's agent process and wraps it in a [[LiveTurn]], for the
  * subprocess backends (claude/codex/gemini/antigravity/pi).
  *
  *   - `spawn` builds the argv and launches the process.
  *   - `build` wraps the live process. If it throws, the process tree is killed
  *     and the failure is rethrown as "Failed to open <sessionLabel> session".
  *
  * Once spawned, the process's environment cookie is swept when the turn scope
  * ends ([[EnvCookieSweep.afterScope]], reporting to `events`) — after the
  * scope body's `live.cancel()` kills the process tree.
  *
  * `sessionLabel` is the backend's descriptor for the failure message —
  * deliberately not the bare backend name, which is pinned by tests.
  */
private[backend] object SubprocessSpawn:

  def open[C](sessionLabel: String, events: OrcaListener)(
      spawn: => PipedCliProcess
  )(build: PipedCliProcess => C)(using ResourceScope, Clock, Processes): C =
    val process = spawn
    releaseAfterScope(EnvCookieSweep.afterScope(process, events))
    try build(process)
    catch
      case e: Exception =>
        // No LiveTurn exists to tear the process down.
        process.sendSigInt()
        process.destroyForciblyTree()
        throw OrcaFlowException(
          s"Failed to open $sessionLabel session: ${e.getMessage}"
        )
