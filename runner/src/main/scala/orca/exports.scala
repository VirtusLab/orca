package orca

// Re-exporting `@assumeSafe` definitions (`JsonData`) needs an experimental
// scope; without one, 3.10.1 reports "class assumeSafe is marked @experimental"
// with no position.
import language.experimental.captureChecking

// Re-exports the user-facing surface from each sub-package so flow scripts can
// pull everything in with a single `import orca.{*, given}`. Mirrors the public
// API the README documents; deliberately omits customisation-only knobs (e.g.
// `orca.plan.PlanPrompts.Planning`) so they stay self-documenting at the call
// site. The flow DSL, StackSettings and Configured live at top-level `orca`
// already, so they need no re-export. Opaque types are aliased at the bottom of
// this file, never `export`ed.

// Usage, Cost/CostBasis and Announcement are carried by OrcaEvent cases, so
// listeners matching them need them in scope; CostTracker is instantiable
// directly by callers via `extraListeners`.
export orca.events.{
  Announcement,
  OrcaEvent,
  OrcaListener,
  Pricing,
  PricingTable,
  ModelPricing,
  Usage,
  Cost,
  CostBasis,
  CostTracker
}
export orca.agents.{
  Agent,
  ClaudeAgent,
  CodexAgent,
  OpencodeAgent,
  PiAgent,
  GeminiAgent,
  GrokAgent,
  AntigravityAgent,
  AgentCall,
  AutonomousAgentCall,
  InteractiveAgentCall,
  Chat,
  ChatCall,
  AutoApprove,
  PromptEvent,
  ToolSet,
  BackendTag,
  Announce,
  Effort
}
export orca.json.{JsonData, schemaFromJsonData, codecFromJsonData}
export orca.effect.Host
export orca.plan.{
  BugReportMatch,
  Epic,
  Plan,
  Roadmap,
  Task,
  Triage,
  WithChat,
  reproduceBug
}
// PrSummary is the result type of openPrFromBranch and summarisePr;
// orcaCommentMarker is the idempotency marker gh.upsertComment keys on;
// recordOpenedPr is for a flow that opens its PR with a bare gh.createPr, and
// bodyWithOpenFindings builds that PR's body and reportOpenFindings prints
// the same sections to the run output.
export orca.pr.{
  bodyWithOpenFindings,
  reportOpenFindings,
  openPrFromBranch,
  openPrIfGitHub,
  orcaCommentMarker,
  recordOpenedPr,
  summarisePr,
  PrSummary
}
// Reviewer-customisation surface: compose your own `List[Reviewer]` and
// `buildReviewers` it into the agents `reviewAndFixLoop` takes. OpenFinding(s)
// is the result type of reviewAndFixLoop/reviewThenFix, and OpenFinding.custom
// records a flow's own; Lint is constructed at the call site for their `lint`
// parameter and LintReport is what the summariser-taking `lint` returns;
// ReviewCheck is implemented for reviewAndFixLoop's `checks`. Location is a
// ReviewFinding and OpenFinding field type, and SkippedReview and
// RejectedFinding OpenFindings ones — needed by any flow that consumes
// findings. reviewOnce returns a ReviewReport of ReviewerFindings.
// consolidateFollowUps files follow-ups as FollowUpTickets, the input
// bodyWithOpenFindings and reportOpenFindings take.
export orca.review.{
  allReviewers,
  buildReviewers,
  consolidateFollowUps,
  lint,
  minimalReviewers,
  reviewAndFixLoop,
  reviewOnce,
  reviewThenFix,
  FollowUpTicket,
  FollowUpTickets,
  Lint,
  LintReport,
  Location,
  OpenFinding,
  OpenFindings,
  RejectedFinding,
  Reviewer,
  ReviewerAgent,
  ReviewerCatalog,
  ReviewerFindings,
  ReviewerPrompts,
  ReviewBatch,
  ReviewCheck,
  ReviewDiff,
  ReviewerSelector,
  ReviewFinding,
  ReviewReport,
  ReviewResult,
  RosterEntry,
  SettledFollowUp,
  SkippedReview
}
// PushFailure is the Left of GitTool.push's Either, NoDefaultBase of
// GitTool.defaultBase's; BuildWaitFailed the same for GitHubTool.waitForBuild;
// GitHubAvailability is what gh.availability() answers with, GitHubUnavailable
// the reason inside its Unavailable arm.
export orca.tools.{
  BuildOutcome,
  BuildStatus,
  BuildWaitFailed,
  Comment,
  GitHubAvailability,
  GitHubUnavailable,
  Issue,
  IssueHandle,
  NoDefaultBase,
  PrHandle,
  PrReadiness,
  PushFailure
}
// Agent-override surface: the wiring an override factory receives, plus each
// backend's default-agent factory (`ClaudeAgents.default(w).opus`, …) and its
// model-tier extensions (`claude.opus`, `codex.mini`, …).
export orca.backend.AgentWiring
export orca.backend.claude.ClaudeAgents
export orca.backend.claude.ClaudeAgents.{
  haiku,
  sonnet,
  opus,
  fable,
  withNetworkTools
}
export orca.backend.codex.CodexAgents
export orca.backend.codex.CodexAgents.mini
export orca.backend.gemini.GeminiAgents
export orca.backend.gemini.GeminiAgents.flash
export orca.backend.grok.GrokAgents
export orca.backend.antigravity.AntigravityAgents
export orca.backend.antigravity.AntigravityAgents.low
export orca.backend.pi.PiAgents
export orca.backend.opencode.OpencodeAgents
export orca.backend.opencode.OpencodeAgents.{
  anthropicOpus,
  anthropicSonnet,
  anthropicHaiku,
  openaiAstra,
  openaiSol,
  openaiLuna,
  withModel
}
export ox.either.orThrow

// Opaque types are aliased, not exported: an exported companion is reached
// through a forwarder `def`, and its members' types then see through the
// opaque type (scala/scala3#24051) — `ReviewerSlug("x")` would type as String.
// ReviewerSlug is Reviewer's name type, FindingId ReviewFinding's and
// OpenFinding's id type.
type Title = orca.plan.Title
val Title: orca.plan.Title.type = orca.plan.Title
type ReviewerSlug = orca.review.ReviewerSlug
val ReviewerSlug: orca.review.ReviewerSlug.type = orca.review.ReviewerSlug
type FindingId = orca.review.FindingId
val FindingId: orca.review.FindingId.type = orca.review.FindingId
type Model = orca.agents.Model
val Model: orca.agents.Model.type = orca.agents.Model
type OpencodeLauncher = orca.backend.opencode.OpencodeLauncher
val OpencodeLauncher: orca.backend.opencode.OpencodeLauncher.type =
  orca.backend.opencode.OpencodeLauncher
