package orca.backend.grok

import orca.agents.{Agent, AgentConfig, GrokAgent}
import orca.backend.AgentWiring
import orca.subprocess.OsProcCliRunner

/** The default grok agent. It runs grok's configured default model; pin another
  * with `grok.withModel(Model("..."))`.
  */
object GrokAgents:

  /** The default grok agent for a run: standard config. */
  def default(wiring: AgentWiring): GrokAgent =
    Agent(
      backend = new GrokBackend(
        OsProcCliRunner,
        GrokBackend.sessionProbe(
          GrokBackend.grokHome(sys.env.get, os.home, wiring.workDir)
        ),
        workDir = wiring.workDir
      ),
      config = AgentConfig(),
      prompts = wiring.prompts,
      events = wiring.events,
      interaction = wiring.interaction,
      defaultName = "main"
    )
