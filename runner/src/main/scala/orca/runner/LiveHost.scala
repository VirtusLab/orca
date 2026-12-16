package orca.runner

import orca.effect.Host

/** The process's live capabilities, for entry points and the code they call:
  * `import orca.runner.LiveHost.given`. The only production mint of a `Host`.
  */
private[orca] object LiveHost:
  given host: Host = Host.live
