package orca.backend

import orca.OrcaFlowException
import orca.effect.{Clock, Processes}
import orca.events.OrcaListener
import orca.concurrency.releaseAfterScope
import orca.prelude.{catching, discard, utf8Bytes}
import orca.subprocess.PipedCliProcess
import ox.ResourceScope

/** Spawns one turn's agent process and wraps it in a [[LiveTurn]], for the
  * subprocess backends (claude/codex/gemini/pi).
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

  /** Writes the prompt to the process's stdin and closes it, for CLIs that read
    * the prompt up to EOF — stdin rather than argv because Linux caps one argv
    * string at 128 KiB. A child that exits without reading stdin fails the
    * write; that is swallowed, so the turn reports the exit code and stderr.
    */
  def sendPrompt(process: PipedCliProcess, prompt: String)(using
      Processes
  ): Unit =
    def send(): Unit =
      process.writeLine(prompt)
      process.closeStdin()
    send().catching[java.io.IOException].discard

  /** The UTF-8 size of `prompt` as [[sendPrompt]] writes it. */
  def promptBytes(prompt: String): Int = utf8Bytes(prompt).length + 1
