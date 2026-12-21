package orca.backend.opencode

import orca.agents.Model

/** The provider-qualified models orca pins by name. Convenience defaults — any
  * id from `opencode models` is valid.
  */
private[opencode] object OpencodeModels:
  val AnthropicOpus: Model = OpencodeModel("anthropic", "claude-opus-5-6")
  val AnthropicSonnet: Model = OpencodeModel("anthropic", "claude-sonnet-5-6")
  val AnthropicHaiku: Model = OpencodeModel("anthropic", "claude-haiku-5-5")

  /** Haiku through the logged-in Claude Code, opencode's `claude-agent`
    * provider.
    */
  val ClaudeAgentHaiku: Model = OpencodeModel("claude-agent", "haiku")
  val OpenaiAstra: Model = OpencodeModel("openai", "gpt-6.3-astra")
  val OpenaiSol: Model = OpencodeModel("openai", "gpt-6.2-sol")
  val OpenaiLuna: Model = OpencodeModel("openai", "gpt-6-luna")
