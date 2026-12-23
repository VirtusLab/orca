package orca.review

import orca.StagePath
import orca.{
  FlowContext,
  FlowSession,
  InStage,
  StackSettings,
  TestFlowControl,
  TestRun
}
import orca.agents.{Agent, BackendTag, SessionId, SessionKey, ToolSet}
import orca.backend.{AgentResult, IdScheme, SessionSupport, TurnRequest}
import orca.json.JsonData
import orca.testkit.{PassthroughPrompts, ScriptedBackend, TestAgent}
import orca.AgentTurnFailed
import orca.events.{EventDispatcher, OrcaEvent, OrcaListener, TurnDebit}
import orca.plan.{Task, Title}
import orca.gitref.CommitHash
import orca.runlog.TestFindingCounter

import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters.*
import scala.util.matching.Regex

/** Shared fixture construction for the `reviewAndFixLoop` tests.
  *
  * The loop takes one [[FlowSession]] (coder + session bundle) and drives its
  * fix turn through the durable [[FlowSession]] door, which needs a
  * [[orca.FlowControl]] (progress store) and [[orca.WorkspaceWrite]] in scope.
  */
object ReviewLoopFixture:

  /** Collects every `Step` message emitted through [[dispatcher]]. Hand the
    * dispatcher to whichever context the test needs — [[control]] here, or a
    * bare `TestFlowContext` for a selector.
    */
  class StepCapture:
    private val steps = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    private val listener: OrcaListener = (e: OrcaEvent) =>
      e match
        case OrcaEvent.Step(msg) => steps.add(msg): Unit
        case _                   => ()
    val dispatcher: EventDispatcher = new EventDispatcher(List(listener))
    def messages: List[String] = steps.toArray.toList.map(_.toString)

  /** A coder [[FlowSession]] over `agent` and a fixed session id, built via the
    * `private[orca]` ctor so no production factory is widened for tests.
    */
  def coderSession(
      coder: FakeAgent,
      id: String = "s"
  ): FlowSession =
    new FlowSession(
      coder.agent.chat(SessionId[BackendTag.ClaudeCode.type](id)),
      SessionKey(name = "coder", stage = StagePath.FlowBody)
    )

  /** A [[TestRun]] (a real temp git repo + progress store) wired to
    * `dispatcher`, so the loop's `emit`s reach the suite's listeners and the
    * fix turn's `progressStore.load()` works. Supplies the givens for a
    * `reviewAndFixLoop` call. `lead` wires the context's lead agent — needed by
    * `ReviewerSelector.default`, whose picker resolves as
    * `ctx.reviewAgent.cheap`, and by `Configured.FromSettings` lint resolution
    * (`Lint(stackSettings.lint, ctx.reviewAgent.cheap)`). `stackSettings` seeds
    * the context's resolved settings for the `FromSettings` tests, and
    * `userPrompt` seeds the context's run prompt. With no `lead`, the context's
    * agent is [[fixNowArbiter]], which the loop's triage falls back to.
    */
  def run(
      dispatcher: EventDispatcher,
      lead: Option[Agent[BackendTag.ClaudeCode.type]] = None,
      stackSettings: StackSettings = StackSettings.empty,
      userPrompt: String = "p"
  ): TestRun =
    TestRun.create(
      dispatcher,
      userPrompt = userPrompt,
      lead = lead.orElse(Some(fixNowArbiter)),
      stackSettings = stackSettings
    )

  /** Like [[run]], but the run carries no starting commit: no header recorded
    * one, or the one it recorded was dropped as unusable. What
    * `ReviewDiff.WholeRun` has to cope with.
    */
  def runWithoutStartingCommit(dispatcher: EventDispatcher): TestRun =
    TestRun.create(
      dispatcher,
      lead = Some(fixNowArbiter),
      startingCommitUsable = false
    )

  /** Like [[run]], but the recorded starting commit resolves to nothing in the
    * repo — what a mid-run rebase (or a fresh clone) leaves behind for
    * `ReviewDiff.WholeRun`'s review-time ancestor probe.
    */
  def runWithUnusableStartingCommit(dispatcher: EventDispatcher): TestRun =
    val base = TestRun.create(dispatcher, lead = Some(fixNowArbiter))
    base.copy(control =
      new TestFlowControl(
        base.control.progressStore,
        base.control.sessionStore,
        CommitHash.from("0" * 40)
      )
    )

/** A [[Task]] carrying only a title — what a test that doesn't exercise the
  * description passes for `reviewAndFixLoop`'s `task`.
  */
private[review] def titled(title: String): Task = Task(Title(title), "")

/** One structured reply a [[FakeAgent]] answers with, as JSON given the prompt
  * — any `JsonData` value converts to one, so a script can mix result types.
  */
private[review] final class Reply(val json: String => String)

private[review] object Reply:
  given [T: JsonData]: Conversion[T, Reply] = t =>
    Reply(_ => ScriptedBackend.json(t))

  given Conversion[FixReply, Reply] = r =>
    Reply: prompt =>
      def refused(entries: List[(String, String)]): List[RefusedFinding] =
        entries.map((name, reason) =>
          RefusedFinding(idIn(prompt, name), reason)
        )
      ScriptedBackend.json(
        FixOutcome(
          fixed = r.fixed.map(idIn(prompt, _)),
          declined = refused(r.declined),
          notAProblem = refused(r.notAProblem)
        )
      )

  given Conversion[TriageReply, Reply] = r =>
    Reply: prompt =>
      def ruled(entries: List[(String, String)]): List[ScopeRuling] =
        entries.map((name, reason) => ScopeRuling(idIn(prompt, name), reason))
      ScriptedBackend.json(
        ScopeRulings(
          project = "a project",
          followUp = ruled(r.followUp),
          fixNow = ruled(r.fixNow),
          drop = ruled(r.drop)
        )
      )

  /** The id `prompt` hands out the finding titled `name` under; `name` itself
    * when it is an id.
    */
  private def idIn(prompt: String, name: String): FindingId =
    val listed = raw"(F\d+) (.*)".r
    if name.matches(raw"F\d+") then FindingId(name)
    else
      prompt.linesIterator
        .collectFirst { case listed(id, `name`) => FindingId(id) }
        .getOrElse(throw new AssertionError(s"'$name' is not in: $prompt"))

/** A fixer's [[FixOutcome]] naming each finding by its title, which becomes the
  * id the fixer's prompt gives it — as numbers can depend on which reviewer
  * finishes first — or by its id. A refusal is `name -> reason`.
  */
private[review] case class FixReply(
    fixed: List[String],
    declined: List[(String, String)],
    notAProblem: List[(String, String)]
)

/** A scope arbiter's [[ScopeRulings]], each `name -> reason`, the name as in
  * [[FixReply]].
  */
private[review] case class TriageReply(
    followUp: List[(String, String)],
    fixNow: List[(String, String)],
    drop: List[(String, String)]
)

/** An agent replying with `outputs` in order, recording each turn; a turn past
  * the end fails without a retry, which is how a test pins that an agent must
  * never run. `onRun` fires before each reply. Structured inputs reach the
  * backend unwrapped ([[PassthroughPrompts]]), so [[seenPrompts]] holds what
  * the caller sent.
  */
private[review] class FakeAgent(
    val name: String,
    outputs: List[Reply] = Nil,
    onRun: () => Unit = () => (),
    sessions: SessionSupport[BackendTag.ClaudeCode.type] =
      SessionSupport.ephemeral(IdScheme.ClientClaimed)
):
  private val remaining = new ConcurrentLinkedQueue[Reply](outputs.asJava)
  private val turns =
    new ConcurrentLinkedQueue[TurnRequest[BackendTag.ClaudeCode.type]]()
  private val tokens = new ConcurrentLinkedQueue[OrcaEvent.UnpricedTurn]()

  val agent: Agent[BackendTag.ClaudeCode.type] = TestAgent(
    new ScriptedBackend(BackendTag.ClaudeCode, sessions):
      protected def reply(
          turn: TurnRequest[BackendTag.ClaudeCode.type]
      ): AgentResult[BackendTag.ClaudeCode.type] =
        turns.add(turn): Unit
        onRun()
        Option(remaining.poll()) match
          case Some(r) => ScriptedBackend.result(r.json(turn.prompt))
          case None    =>
            throw new AgentTurnFailed(
              s"$name: no reply scripted",
              TurnDebit.Unobserved
            )
    ,
    name,
    events = {
      case t: OrcaEvent.UnpricedTurn => tokens.add(t): Unit
      case _                         => ()
    },
    prompts = PassthroughPrompts
  )

  /** Session ids this agent was called with, in invocation order. Tests assert
    * the loop threaded a stable id across rounds.
    */
  def seenSessions: List[SessionId[BackendTag.ClaudeCode.type]] =
    turns.asScala.toList.map(_.session)

  /** Inputs this agent was sent, in invocation order. */
  def seenPrompts: List[String] = turns.asScala.toList.map(_.prompt)

  /** The tool set each turn ran with, in invocation order. */
  def seenToolSets: List[ToolSet] = turns.asScala.toList.map(_.config.tools)

  /** The `(name, role)` each turn was attributed to, in invocation order. */
  def seenIdentities: List[(String, Option[String])] =
    tokens.asScala.toList.map(t => (t.agent, t.role))

/** A finding whose title doubles as its description, with no location or
  * suggestion — the shape the review tests assert on.
  */
private[review] def finding(desc: String): ReviewFinding =
  ReviewFinding(
    title = Title(desc),
    description = desc,
    location = None,
    suggestion = None,
    reopens = None
  )

/** `findings` as one source of a run's first review reports them: `F1`, `F2`, …
  */
private[review] def reported(
    findings: List[ReviewFinding],
    origin: FindingOrigin = FindingOrigin.Reviewer
): List[IdentifiedFinding] =
  IdentifiedFinding.reported(
    new TestFindingCounter,
    origin,
    RecordedFindings.empty,
    findings
  )

/** A [[ReviewerAgent]] over `agent`, its definition named after the agent —
  * what the loop entry points take. `description` and `filePattern` are what
  * [[ReviewerSelector.agentDriven]] reads off the definition. The system prompt
  * is empty: a fake agent ignores it.
  */
private[review] def asReviewer(
    fake: FakeAgent,
    description: String = "reviews things",
    filePattern: Option[Regex] = None
): ReviewerAgent[BackendTag.ClaudeCode.type] =
  val agent = fake.agent
  ReviewerAgent(
    Reviewer(
      ReviewerSlug(agent.name),
      description,
      systemPrompt = "",
      filePattern
    ),
    agent
  )

/** A [[ReviewerSelector]] that does nothing at prepare time and narrows each
  * round with `narrow(roster, history)`.
  */
private[review] def selector(
    narrow: (List[RosterEntry], List[ReviewBatch]) => List[RosterEntry]
): ReviewerSelector = new ReviewerSelector:
  def prepare(
      all: List[RosterEntry],
      taskTitle: Title,
      changedFiles: List[String]
  )(using FlowContext, InStage, orca.effect.Host) =
    history => narrow(all, history)

/** A scope arbiter replying `rulings` in turn, one per triage. */
private[review] def arbiter(rulings: TriageReply*): FakeAgent =
  new FakeAgent("arbiter", outputs = rulings.toList.map(r => r: Reply))

/** A ruling triaging each `(title, reason)` as a follow-up. */
private[review] def triagedAsFollowUps(
    rulings: (String, String)*
): TriageReply =
  triagedAs(followUps = rulings.toList, dropped = Nil)

/** A ruling triaging `followUps` and closing `dropped`, each a
  * `(title, reason)`.
  */
private[review] def triagedAs(
    followUps: List[(String, String)],
    dropped: List[(String, String)]
): TriageReply =
  TriageReply(followUp = followUps, fixNow = Nil, drop = dropped)

/** A scope arbiter that rules every finding it is asked about fix now, however
  * often it is asked — the arbiter a test that isn't about triage runs with.
  */
private[review] val fixNowArbiter: Agent[BackendTag.ClaudeCode.type] =
  val key = raw"(F\d+) .*".r
  TestAgent(
    ScriptedBackend.replying(BackendTag.ClaudeCode): turn =>
      val asked = turn.prompt
        .split("Findings to triage:", 2)
        .lift(1)
        .toList
        .flatMap(_.linesIterator)
        .collect { case key(k) => ScopeRuling(FindingId(k), "asked for") }
      ScriptedBackend.json(
        ScopeRulings(
          project = "a project",
          followUp = Nil,
          fixNow = asked,
          drop = Nil
        )
      )
    ,
    "fix-now-arbiter",
    prompts = PassthroughPrompts
  )
