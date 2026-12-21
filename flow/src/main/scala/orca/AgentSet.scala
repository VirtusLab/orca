package orca

import orca.agents.{
  Agent,
  AntigravityAgent,
  BackendTag,
  ClaudeAgent,
  CodexAgent,
  GeminiAgent,
  Model,
  OpencodeAgent,
  PiAgent,
  GrokAgent
}
import orca.settings.AgentSpec

/** The per-backend agents a run wires. The runtime resolves the three role
  * agents (ADR 0020) from settings against this set before the [[FlowContext]]
  * exists; the per-role programmatic overrides on `flow(...)` (`planningAgent =
  * Some(_.claude.opus)`, …) are also selectors resolved against it.
  * [[FlowContext]] extends this trait, so inside a flow body the same accessors
  * resolve through the context.
  */
trait AgentSet:
  def claude: ClaudeAgent
  def codex: CodexAgent
  def opencode: OpencodeAgent
  def pi: PiAgent
  def gemini: GeminiAgent
  def grok: GrokAgent

  def antigravity: AntigravityAgent

  /** Resolve the per-backend agent named by `tag` — the single place a
    * [[BackendTag]] maps to a wired agent, so a renamed or added case is one
    * match to update. `WiredAgents.byTag` and `RoleAgents` both resolve through
    * it.
    */
  private[orca] def agentFor(tag: BackendTag): Agent[?] = tag match
    case BackendTag.ClaudeCode  => claude
    case BackendTag.Codex       => codex
    case BackendTag.Opencode    => opencode
    case BackendTag.Pi          => pi
    case BackendTag.Gemini      => gemini
    case BackendTag.Grok        => grok
    case BackendTag.Antigravity => antigravity

  /** [[agentFor]] with a settings value's model pin and effort applied. */
  private[orca] def agentFor(spec: AgentSpec): Agent[?] =
    val agent = agentFor(spec.backend)
    val pinned = spec.model.fold(agent)(m => agent.withModel(Model(m)))
    spec.effort.fold(pinned)(pinned.withCheckedEffort)

  /** True when `a` runs on one of the wired backends — one of this set's agents
    * itself or a builder-derived sibling (`_.claude.opus`, `.withReadOnly`, …).
    * Used only for the foreign-lead warning.
    */
  private[orca] def isWiredBackend(a: Agent[?]): Boolean =
    BackendTag.values.exists(t => agentFor(t).sharesBackendWith(a))
