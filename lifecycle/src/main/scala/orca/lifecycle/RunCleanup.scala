package orca.lifecycle

import orca.effect.Processes
import orca.events.OrcaEvent
import orca.prelude.*
import orca.review.OsGateShell
import orca.settings.StackCommand

/** The project's `cleanup` commands: they stop what a run leaves running, such
  * as a build server.
  */
private[orca] object RunCleanup:

  /** Runs every command through `bash -c` in `workDir`, in order. A failing one
    * is announced and the rest still run; it never changes the run's outcome.
    */
  def run(
      commands: List[StackCommand],
      workDir: os.Path,
      emit: OrcaEvent => Unit
  )(using Processes): Unit =
    commands.foreach: command =>
      emit(OrcaEvent.Step(outcome(command.value, workDir)))

  private def outcome(command: String, workDir: os.Path)(using
      Processes
  ): String =
    try
      val result = OsGateShell.run(command, workDir)
      if result.exitCode == 0 then s"cleanup: ran `$command`"
      else
        val lastLine = result.stdout.trim.linesIterator.toList.lastOption
        s"warning: cleanup: `$command` exited ${result.exitCode}" +
          lastLine.fold("")(line => s": $line")
    catch
      case NonFatal(e) =>
        s"warning: cleanup: `$command` could not run: ${e.getMessage}"
