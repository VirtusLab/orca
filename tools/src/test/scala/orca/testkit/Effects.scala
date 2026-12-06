package orca.testkit

import orca.effect.Host
import orca.events.OrcaListener
import orca.tools.OsGitTool

/** Ambient capabilities, and the effectful helpers built from them, for tests.
  * `import Effects.given` provides every capability.
  */
object Effects:
  given host: Host = Host.ambient

  def gitTool(
      workDir: os.Path,
      events: OrcaListener = OrcaListener.noop
  ): OsGitTool =
    OsGitTool(workDir, events)
