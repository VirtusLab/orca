package orca

import orca.review.ReviewerCatalog
import orca.tools.FsTool
import orca.tools.GitTool
import orca.tools.GitHubTool
import orca.agents.{
  Agent,
  AntigravityAgent,
  ClaudeAgent,
  CodexAgent,
  GeminiAgent,
  OpencodeAgent,
  PiAgent,
  GrokAgent
}

// Top-level accessors that resolve against the ambient FlowContext.
// Flow scripts can write `git.push()` or `claude.ask(...)`
// instead of `summon[FlowContext].git.push()`.

def claude(using ctx: FlowContext): ClaudeAgent = ctx.claude
def codex(using ctx: FlowContext): CodexAgent = ctx.codex
def opencode(using ctx: FlowContext): OpencodeAgent = ctx.opencode
def pi(using ctx: FlowContext): PiAgent = ctx.pi
def gemini(using ctx: FlowContext): GeminiAgent = ctx.gemini
def grok(using ctx: FlowContext): GrokAgent = ctx.grok
def antigravity(using ctx: FlowContext): AntigravityAgent = ctx.antigravity
def git(using ctx: FlowContext): GitTool = ctx.git
def gh(using ctx: FlowContext): GitHubTool = ctx.gh
def fs(using ctx: FlowContext): FsTool = ctx.fs
def userPrompt(using ctx: FlowContext): String = ctx.userPrompt

/** The planning-role agent (ADR 0020): resolved from settings (`planningAgent =
  * harness[:model][@effort]`), default claude. Reference it in `Plan.*` calls
  * instead of a concrete accessor so planning follows whichever backend the
  * settings name.
  */
def planningAgent(using ctx: FlowContext): Agent[?] = ctx.planningAgent

/** The coding-role agent — the run's primary: implementer sessions, branch
  * naming, stack discovery, and default commit messages run here. Reference it
  * in a body instead of a concrete accessor (`claude`/`codex`) so the flow
  * follows whichever backend `codingAgent = harness[:model][@effort]` in
  * settings names.
  *
  * Two ways to drive a model: a role accessor
  * (`codingAgent`/`planningAgent`/`reviewAgent`) is backend-agnostic — settings
  * choose the harness. A concrete accessor + tier (`claude.opus`, `codex.mini`)
  * names a specific backend/tier for a one-off call; name the tier first, then
  * constraints (`claude.opus.withReadOnly`).
  */
def codingAgent(using ctx: FlowContext): Agent[?] = ctx.codingAgent

/** The review-role agent: `allReviewers(reviewAgent)`, the reviewer-picker and
  * the lint summariser default to its tiers.
  */
def reviewAgent(using ctx: FlowContext): Agent[?] = ctx.reviewAgent

/** The reviewer definitions this run works from — the shipped set with any
  * `.orca/reviewers/` or user-global `.md` file layered over it. `allReviewers`
  * and `minimalReviewers` read it for you; reach for it directly to pick a
  * subset yourself.
  */
def reviewerCatalog(using ctx: FlowContext): ReviewerCatalog =
  ctx.reviewerCatalog
