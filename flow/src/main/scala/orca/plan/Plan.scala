package orca.plan

import orca.effect.Host
import orca.{FlowContext, InStage, OrcaFlowException}
import orca.agents.{Announce, Agent}
import orca.json.{JsonData, given}

import scala.annotation.unused

/** A development plan: an ordered list of [[Task]]s the agent works through on
  * a single branch, plus a `brief` — a concise codebase briefing the
  * implementing agents rely on. The brief is always present: it is part of the
  * planner's structured output, and feeds the implementer session seed (ADR
  * 0018 §2.6).
  *
  * `id` is a kebab-case identifier for the plan itself (it heads the markdown
  * render), NOT the git branch name: the flow derives and announces its own
  * branch at setup via [[orca.BranchNamingStrategy]], so the two can differ.
  *
  * ==Planning grid==
  *
  * The entry points form an orthogonal `mode × operation` grid:
  *
  *   - **mode** — [[Plan.autonomous]] (single agentic turn, read-only, no
  *     human) or [[Plan.interactive]] (a conversation the agent can drive via
  *     `ask_user`).
  *   - **operation** — `from` (produce a [[Plan]] directly), `roadmap` (split a
  *     large request into a [[Roadmap]] of epics) or `triage` (assess a request
  *     into a [[Triage]] verdict).
  *
  * Every cell returns a [[WithChat]] — the result plus the chat that produced
  * it. A `WithChat[Plan]` can be critiqued and revised with [[Plan.reviewed]],
  * or discarded for a fresh implementer session.
  *
  * As a single case class it is a valid stage result (ADR 0018 §2.3) — the
  * progress log, not a plan file, is what resume reads.
  */
case class Plan(
    id: String,
    description: String,
    tasks: List[Task],
    brief: String
) derives JsonData:

  /** Prompt for `task`: its description, with the shared brief prepended when
    * present (an empty brief yields the description verbatim).
    */
  def taskPrompt(task: Task): String =
    if brief.isEmpty then task.description
    else s"$brief\n\n---\n\n${task.description}"

object Plan:

  /** Autonomous planning — a single agentic turn, no human in the loop. The
    * agent runs `NetworkOnly`: it can verify claims via Read/Grep and read-only
    * network (issues/PRs/web) but can't edit during the planning turn (see
    * [[autonomousResult]] for the per-backend guarantee).
    *
    * Each operation returns a [[WithChat]]: the read-only planning chat is
    * still resumable by a later writable call, so the caller can continue it
    * into implementation or discard it for a fresh session.
    */
  object autonomous:
    /** Produce a [[Plan]] directly from `userPrompt`. */
    def from(
        userPrompt: String,
        agent: Agent[?],
        instructions: String = PlanPrompts.Planning
    )(using FlowContext, InStage, Host): WithChat[Plan] =
      autonomousResult[Plan, Plan](agent, userPrompt, instructions)(identity)

    /** Skeptically assess `request` (a bug report, feature request or other
      * ask) into a [[Triage]] verdict: reject with a reply, or accept as a
      * testable bug, an untestable bug or a change.
      */
    def triage(
        request: String,
        agent: Agent[?],
        instructions: String = PlanPrompts.Triage
    )(using FlowContext, InStage, Host): WithChat[Triage] =
      autonomousResult[TriageReply, Triage](agent, request, instructions)(r =>
        getOrFail(r.toTriage)
      )

    /** Split `userPrompt` into a [[Roadmap]] of epics, each planned into tasks
      * later with [[from]] and [[Roadmap.epicPrompt]].
      */
    def roadmap(
        userPrompt: String,
        agent: Agent[?],
        instructions: String = PlanPrompts.Roadmap
    )(using FlowContext, InStage, Host): WithChat[Roadmap] =
      autonomousResult[Roadmap, Roadmap](agent, userPrompt, instructions)(
        identity
      )

  /** Interactive planning — opens a conversation the user can drive (clarifying
    * questions, refinements) before the agent produces the result. Not
    * read-only: the prompt is what forbids edits here, and the user sees any
    * violation. The tier was picked when read-only was believed to cost the
    * `ask_user` MCP tool; claude's `--tools` allowlist does not, so this is
    * revisitable. Use [[autonomous]] when no clarifying questions are needed.
    *
    * Each operation returns a [[WithChat]] so the conversation can carry into
    * implementation.
    */
  object interactive:
    /** Produce a [[Plan]] directly from `userPrompt`. */
    def from(
        userPrompt: String,
        agent: Agent[?],
        instructions: String = PlanPrompts.Planning
    )(using FlowContext, InStage, Host): WithChat[Plan] =
      interactiveResult[Plan, Plan](agent, userPrompt, instructions)(
        identity
      )

    /** Assess `request` into a [[Triage]] verdict, able to ask whoever asked
      * clarifying questions before deciding.
      */
    def triage(
        request: String,
        agent: Agent[?],
        instructions: String = PlanPrompts.Triage
    )(using FlowContext, InStage, Host): WithChat[Triage] =
      interactiveResult[TriageReply, Triage](agent, request, instructions)(r =>
        getOrFail(r.toTriage)
      )

    /** Split `userPrompt` into a [[Roadmap]] of epics, able to ask clarifying
      * questions first.
      */
    def roadmap(
        userPrompt: String,
        agent: Agent[?],
        instructions: String = PlanPrompts.Roadmap
    )(using FlowContext, InStage, Host): WithChat[Roadmap] =
      interactiveResult[Roadmap, Roadmap](agent, userPrompt, instructions)(
        identity
      )

  /** Append the operation's instruction block to the caller's input. */
  private def withInstructions(input: String, instructions: String): String =
    s"$input\n\n$instructions"

  /** Surface a structured-contract violation (a `toTriage` `Left`) as a flow
    * failure. The decode succeeded but the field combination was incoherent
    * past the retry loop, so it's a system-level failure.
    */
  private def getOrFail[A](result: Either[String, A]): A =
    result.fold(msg => throw OrcaFlowException(msg), identity)

  /** Run one autonomous turn producing wire type `O`, convert it to the public
    * result `A`, and pair it with the chat. Shared by every `autonomous.*`
    * operation.
    *
    * Runs `NetworkOnly`: reads plus read-only network, so the planner can fetch
    * an issue/PR and verify external claims. How strongly each backend blocks
    * edits varies — see the enforcement matrix in `AGENTS.md`. Reviewers and
    * the post-planning `reviewed` turns default to plain `withReadOnly`
    * instead, with no network.
    */
  private def autonomousResult[O: JsonData: Announce, A](
      agent: Agent[?],
      input: String,
      instructions: String
  )(convert: O => A)(using
      @unused ctx: FlowContext,
      ev: InStage,
      host: Host
  ): WithChat[A] =
    // The planning turn runs on the restricted (NetworkOnly) sibling, but the
    // chat handed out is bound to the BASE agent, so a continuation regains the
    // caller's full capability — the restriction stays per-turn.
    val chat = agent.chat()
    val raw = chat
      .withAgent(_.withNetworkOnly)
      .resultAs[O]
      .autonomous
      .run(withInstructions(input, instructions))
    WithChat(chat, convert(raw))(input)

  /** Interactive counterpart to [[autonomousResult]] — no per-turn restriction
    * (interactive planning runs with normal permissions, see [[interactive]]),
    * so the chat is minted on `agent` directly.
    */
  private def interactiveResult[O: JsonData: Announce, A](
      agent: Agent[?],
      input: String,
      instructions: String
  )(convert: O => A)(using
      @unused ctx: FlowContext,
      ev: InStage,
      host: Host
  ): WithChat[A] =
    val chat = agent.chat()
    val raw = chat
      .resultAs[O]
      .interactive
      .run(withInstructions(input, instructions))
    WithChat(chat, convert(raw))(input)

  // Defined here to keep `reviewed` in the implicit scope of `WithChat[Plan]`.

  extension (planned: WithChat[Plan])
    /** Have the plan critiqued, then revised by its planner. The critic runs in
      * a fresh conversation, so it judges the plan against the request and the
      * code without the planner's assumptions; the planner then resumes its
      * conversation, weighs each point, and returns the improved plan (brief
      * included) paired with the (same) chat.
      *
      * Both turns run read-only on `variant` of the agent the planning call was
      * given — e.g. `_.cheap` or `_.withName("plan-review")`; the handed-back
      * chat keeps the original binding.
      */
    def reviewed(
        critiqueInstructions: String = PlanPrompts.Critique,
        reviseInstructions: String = PlanPrompts.Revise,
        variant: Agent[?] => Agent[?] = a => a
    )(using FlowContext, InStage, Host): WithChat[Plan] =
      critiqueThenRevise(
        planned,
        critiqueInstructions,
        reviseInstructions,
        variant,
        render(planned.value)
      )

  /** A critic in a fresh conversation judges `rendered` against the request;
    * then `planned`'s own chat revises it. Both turns run on `variant` of the
    * read-only agent. Shared by every `reviewed` extension.
    */
  private[plan] def critiqueThenRevise[A: JsonData: Announce](
      planned: WithChat[A],
      critiqueInstructions: String,
      reviseInstructions: String,
      variant: Agent[?] => Agent[?],
      rendered: String
  )(using @unused ctx: FlowContext, ev: InStage, host: Host): WithChat[A] =
    val critique = variant(planned.chat.agent.withReadOnly)
      .chat()
      .run(
        s"$critiqueInstructions\n\n# Request\n\n${planned.request}\n\n$rendered"
      )
    val improved = planned.chat
      .withAgent(agent => variant(agent.withReadOnly))
      .resultAs[A]
      .autonomous
      .run(s"$reviseInstructions\n\n# Critique\n\n$critique\n\n$rendered")
    WithChat(planned.chat, improved)(planned.request)

  /** Empty plans render as nothing — surfacing "0 tasks planned" muddies the
    * picture; a planning failure is more useful as an explicit `fail(...)` from
    * the script.
    */
  given Announce[Plan] = Announce.from: plan =>
    if plan.tasks.isEmpty then ""
    else
      val plural = if plan.tasks.size == 1 then "" else "s"
      // No branch name here: `id` is the plan's own identifier, not the git
      // branch (derived and announced separately at setup).
      val header = s"Planned ${plan.tasks.size} task$plural:"
      val body = plan.tasks.map(t => s"  - ${t.title}").mkString("\n")
      s"$header\n$body"

  /** Render a plan to markdown (tasks as plain bullets, the brief as a trailing
    * `## Brief` section). Used by [[Plan.reviewed]] to feed the plan to the
    * critic and the planner, and usable as a human-readable summary. Never
    * parsed back — the progress log is the sole resume mechanism (ADR 0018
    * §2.8).
    */
  def render(plan: Plan): String =
    val base = renderPlan(plan)
    if plan.brief.trim.isEmpty then base
    else s"$base\n## Brief\n\n${plan.brief.stripLineEnd}\n"

  private def renderPlan(plan: Plan): String =
    val header = s"# Plan: ${plan.id}\n"
    val descriptionBlock =
      if plan.description.trim.isEmpty then ""
      else s"\n${plan.description.stripLineEnd}\n"
    val body = plan.tasks
      .map: t =>
        s"\n## Task: ${t.title}\n\n${t.description.stripLineEnd}\n"
      .mkString
    header + descriptionBlock + body
