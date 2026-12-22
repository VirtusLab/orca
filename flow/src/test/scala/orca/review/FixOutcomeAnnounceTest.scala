package orca.review

import orca.testkit.Effects.given
import orca.testkit.ScriptedBackend
import orca.agents.{
  AgentCall,
  AgentConfig,
  Announce,
  BackendTag,
  DefaultPrompts
}
import orca.backend.{AgentResult, Interaction, ObservedTurn, TurnRequest}
import orca.events.{Announcement, OrcaEvent, OrcaListener}
import orca.plan.Title
import ox.supervised

import java.util.concurrent.atomic.AtomicReference

/** Reproduces the review-fix turn's backend call with a canned `FixOutcome`
  * payload — no subprocess, just [[AgentCall]] wired to a fake [[AgentBackend]]
  * — to pin the actual leak: without `FixOutcome`'s `Announce` instance,
  * `emitStructuredResult` resolves the catch-all and the raw JSON renders under
  * the same `●` glyph as prose (ADR 0008), on top of the fix loop's own "Fixed
  * N, declined N" line.
  */
private class CannedBackend(output: String)
    extends ScriptedBackend(BackendTag.Pi):
  protected def reply(
      turn: TurnRequest[BackendTag.Pi.type]
  ): AgentResult[BackendTag.Pi.type] = ScriptedBackend.result(output)

class FixOutcomeAnnounceTest extends munit.FunSuite:
  private given orca.InStage = orca.InStage.unsafe

  // The autonomous path never calls `drive` — only stands in so
  // `AgentCall`'s constructor is satisfied.
  private val stubInteraction: Interaction = new Interaction:
    val listeners: List[OrcaListener] = Nil
    def drive[B <: BackendTag](
        turn: ObservedTurn[B]
    )(using orca.effect.Host): AgentResult[B] =
      throw new UnsupportedOperationException("test stub")

  test(
    "the fix turn's StructuredResult is Silent, not the raw-JSON fallback"
  ):
    val backend = new CannedBackend(
      """{"fixed":["Fix the thing"],"declined":[],"notAProblem":[]}"""
    )
    val seen = AtomicReference[List[OrcaEvent]](Nil)
    val call = new AgentCall[BackendTag.Pi.type, FixOutcome](
      backend = backend,
      config = AgentConfig(),
      prompts = DefaultPrompts,
      events = (e: OrcaEvent) => { val _ = seen.updateAndGet(e :: _) },
      interaction = stubInteraction,
      agentName = "coder"
    )
    supervised:
      val outcome = call.autonomous.run(
        FixRequest(
          instructions = "fix it",
          findings = Nil
        )
      )
      assertEquals(
        outcome,
        FixOutcome(
          fixed = List(Title("Fix the thing")),
          declined = Nil,
          notAProblem = Nil
        )
      )
      val announcements = seen.get().collect {
        case r: OrcaEvent.StructuredResult => r.announcement
      }
      assertEquals(announcements, List(Announcement.Silent))

  test("the scope arbiter's rulings are Silent"):
    val rulings = ScopeRulings(
      project = "a project",
      followUp = List(ScopeRuling(Title("nit"), "not asked for")),
      fixNow = Nil,
      drop = Nil
    )
    assertEquals(
      Announce.announcement(summon[Announce[ScopeRulings]], rulings),
      Announcement.Silent
    )
