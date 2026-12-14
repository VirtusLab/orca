package orca.testkit

import orca.effect.Host

/** Live capabilities for tests: `import Effects.given`. */
object Effects:
  given host: Host = Host.live
