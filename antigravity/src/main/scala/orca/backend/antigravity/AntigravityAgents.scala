package orca.backend.antigravity

import orca.agents.{Agent, AgentConfig, AntigravityAgent}
import orca.backend.AgentWiring
import orca.subprocess.OsProcCliRunner

/** The default Antigravity CLI agent and its model tiers. */
object AntigravityAgents:

  /** The default agy agent for a run: `gemini-4-hydrogen`, whose effort
    * `withEffort` sets; `.low` opts down for cheap one-shots.
    */
  def default(wiring: AgentWiring): AntigravityAgent =
    Agent(
      backend =
        new AntigravityBackend(OsProcCliRunner, workDir = wiring.workDir),
      config = AgentConfig(model = Some(AntigravityModels.Default)),
      prompts = wiring.prompts,
      events = wiring.events,
      interaction = wiring.interaction,
      defaultName = "main"
    )

  extension (agent: AntigravityAgent)
    def low: AntigravityAgent = agent.withModel(AntigravityModels.Cheap)
