package orca.backend.cursor

import orca.agents.{Agent, AgentConfig, CursorAgent}
import orca.backend.AgentWiring
import orca.subprocess.OsProcCliRunner

/** The default cursor agent. `cursor.composer` pins Composer; any other id
  * `cursor-agent --model` accepts goes through
  * `cursor.withModel(Model("..."))`.
  */
object CursorAgents:

  /** The default cursor agent for a run: Composer pinned. */
  def default(wiring: AgentWiring): CursorAgent =
    Agent(
      backend = new CursorBackend(
        OsProcCliRunner,
        CursorBackend.historyProbe(
          OsProcCliRunner,
          CursorProfile.chatsRoot(wiring.workDir)
        ),
        workDir = wiring.workDir
      ),
      config = AgentConfig(model = Some(CursorModels.Composer)),
      prompts = wiring.prompts,
      events = wiring.events,
      interaction = wiring.interaction,
      defaultName = "main"
    )

  extension (agent: CursorAgent)
    def composer: CursorAgent = agent.withModel(CursorModels.Composer)
