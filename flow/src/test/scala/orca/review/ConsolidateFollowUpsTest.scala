package orca.review

import orca.testkit.Effects.given
import orca.{FlowContext, InStage, TestFlowContext}
import orca.agents.{Agent, BackendTag}
import orca.events.{EventDispatcher, OrcaEvent, OrcaListener}
import orca.plan.Title
import orca.testkit.{PassthroughPrompts, ScriptedBackend, TestAgent}

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

class ConsolidateFollowUpsTest extends munit.FunSuite:

  private given InStage = InStage.unsafe

  private def followUp(id: String, title: String): OpenFinding =
    OpenFinding(
      FindingId(id),
      Title(title),
      OpenReason.OutOfScope(s"$title is not asked for"),
      None
    )

  private val cache = followUp("S1", "Cache the parser")
  private val reuse = followUp("S2", "Reuse the parsed config")
  private val retry = followUp("R1.I1.1", "Retry on timeout")

  private def open(findings: OpenFinding*): OpenFindings =
    OpenFindings(findings.toList, skipped = None, notAProblem = Nil)

  /** What one call produced, how many turns it took and the steps it printed.
    */
  private case class Outcome(
      tickets: FollowUpTickets,
      turns: Int,
      steps: List[String]
  )

  private def consolidate(open: OpenFindings)(reply: => String): Outcome =
    val turns = new AtomicInteger(0)
    val steps = new ConcurrentLinkedQueue[String]()
    val listener: OrcaListener =
      case OrcaEvent.Step(message) => steps.add(message): Unit
      case _                       => ()
    given FlowContext = new TestFlowContext(new EventDispatcher(List(listener)))
    val agent: Agent[BackendTag.ClaudeCode.type] = TestAgent(
      ScriptedBackend.replying(BackendTag.ClaudeCode): _ =>
        turns.incrementAndGet(): Unit
        reply
      ,
      "planner",
      prompts = PassthroughPrompts
    )
    val tickets = consolidateFollowUps(open, agent)
    Outcome(tickets, turns.get(), steps.asScala.toList)

  private def drafts(
      tickets: List[TicketDraft],
      settled: List[SettledDraft] = Nil
  ): String =
    ScriptedBackend.json(TicketDrafts(tickets, settled))

  test("two follow-ups that are one piece of work share a ticket"):
    val outcome = consolidate(open(cache, reuse)):
      drafts(
        List(TicketDraft("Cache parsing", "Parse once.", List("[F1]", "F2")))
      )
    assertEquals(
      outcome.tickets,
      FollowUpTickets(
        List(
          FollowUpTicket(
            Title("Cache parsing"),
            "Parse once.",
            List(cache, reuse)
          )
        ),
        settled = Nil
      )
    )

  test("a label echoed with its title still names its follow-up"):
    val outcome = consolidate(open(cache, reuse)):
      drafts(
        List(
          TicketDraft(
            "Cache parsing",
            "Parse once.",
            List("[F1] Cache the parser", "F2: Reuse the parsed config")
          )
        )
      )
    assertEquals(
      outcome.tickets.tickets.flatMap(_.findings),
      List(cache, reuse)
    )

  test("a label that matches no follow-up is said in a step"):
    val outcome = consolidate(open(cache, reuse)):
      drafts(
        List(
          TicketDraft("Cache parsing", "Parse once.", List("F1", "F2", "F3"))
        )
      )
    assertEquals(
      outcome.steps,
      List("Follow-up tickets named F3, which matched no follow-up")
    )

  test("a follow-up the reply finds settled is left out of the tickets"):
    val outcome = consolidate(open(cache, retry)):
      drafts(
        List(TicketDraft("Retry", "Retry once.", List("F2"))),
        settled = List(SettledDraft("F1", "task 2 caches it"))
      )
    assertEquals(
      outcome.tickets.settled,
      List(SettledFollowUp(cache, "task 2 caches it"))
    )
    assertEquals(outcome.tickets.tickets.flatMap(_.findings), List(retry))

  test("a follow-up the reply misses becomes a ticket of its own"):
    val outcome = consolidate(open(cache, retry)):
      drafts(List(TicketDraft("Retry", "Retry once.", List("F2"))))
    assertEquals(
      outcome.tickets.tickets.last,
      FollowUpTicket(cache.title, cache.reasonLine, List(cache))
    )

  test("two follow-ups sharing an id are placed apart"):
    val otherLoop = followUp("S1", "Log the retries")
    val outcome = consolidate(open(cache, otherLoop)):
      drafts(
        List(TicketDraft("Log retries", "Log each retry.", List("F2"))),
        settled = List(SettledDraft("F1", "task 2 caches it"))
      )
    assertEquals(
      outcome.tickets,
      FollowUpTickets(
        List(
          FollowUpTicket(
            Title("Log retries"),
            "Log each retry.",
            List(otherLoop)
          )
        ),
        List(SettledFollowUp(cache, "task 2 caches it"))
      )
    )

  test("a failed call falls back to one ticket per follow-up, said in a step"):
    val outcome = consolidate(open(cache, retry)):
      throw new RuntimeException("backend down")
    assertEquals(outcome.tickets, FollowUpTickets.oneEach(open(cache, retry)))
    assert(
      outcome.steps.exists(_.contains("could not group the follow-ups")),
      outcome.steps
    )

  test("no follow-ups make no call"):
    val nonFollowUp =
      OpenFinding(FindingId("S9"), Title("Null"), OpenReason.NoFixes, None)
    val outcome = consolidate(open(nonFollowUp)):
      fail("the agent must not be asked")
    assertEquals(
      (outcome.turns, outcome.tickets),
      (0, FollowUpTickets(Nil, settled = Nil))
    )
