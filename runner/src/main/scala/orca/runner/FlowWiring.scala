package orca.runner

import orca.agents.{
  AntigravityAgent,
  ClaudeAgent,
  CodexAgent,
  DefaultPrompts,
  GeminiAgent,
  GrokAgent,
  OpencodeAgent,
  PiAgent,
  Prompts
}
import orca.backend.AgentWiring
import orca.effect.Host
import orca.tools.{FsTool, GitHubTool, RuntimeGit}
import ox.Ox

/** The per-run tool/agent override bundle `flow(...)` collects from its named
  * arguments. One value tunnels through `runFlow` → `WiredAgents.build` instead
  * of ten positional parameters repeated at each layer; adding a backend is one
  * field here plus one arm in `WiredAgents.build`.
  *
  * Agent overrides are `AgentWiring => (Ox, Host) ?=> Agent` factories, not
  * prebuilt agents: the runtime hands the factory the attempt's [[AgentWiring]]
  * (event sink, interaction, workDir, prompts) so a user agent is wired into
  * the same dispatcher as the defaults — costs/steps reach the tracker and
  * terminal. Every agent field shares the `(Ox, Host) ?=>` shape even though
  * not every default factory needs both; a plain `AgentWiring => Agent` lambda
  * literal auto-adapts to the shape.
  */
private[orca] case class FlowWiring(
    claude: Option[AgentWiring => (Ox, Host) ?=> ClaudeAgent] = None,
    codex: Option[AgentWiring => (Ox, Host) ?=> CodexAgent] = None,
    opencode: Option[AgentWiring => (Ox, Host) ?=> OpencodeAgent] = None,
    pi: Option[AgentWiring => (Ox, Host) ?=> PiAgent] = None,
    gemini: Option[AgentWiring => (Ox, Host) ?=> GeminiAgent] = None,
    grok: Option[AgentWiring => (Ox, Host) ?=> GrokAgent] = None,
    antigravity: Option[AgentWiring => (Ox, Host) ?=> AntigravityAgent] = None,
    // Set only by tests: `flow(...)` has no `git` argument.
    git: Option[RuntimeGit] = None,
    gh: Option[GitHubTool] = None,
    fs: Option[FsTool] = None,
    prompts: Prompts = DefaultPrompts
)
