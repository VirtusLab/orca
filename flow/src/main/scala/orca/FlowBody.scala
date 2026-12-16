package orca

import orca.effect.Host

/** What `flow(...)` runs: a body given the run's context, the authority to
  * start stages, and every capability.
  */
type FlowBody = (FlowContext, FlowControl, Host) ?=> Unit
