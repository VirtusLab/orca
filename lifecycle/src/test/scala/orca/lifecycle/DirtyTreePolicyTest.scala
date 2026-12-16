package orca.lifecycle

import orca.effect.Terminal

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/** The dirty-tree decision on its own: no repository, no terminal. The
  * terminal's probes and questions are counted, since "was the user asked at
  * all" is half of what these cells promise.
  */
class DirtyTreePolicyTest extends munit.FunSuite:

  private def fresh(dirtyCount: Int): DirtyTreeFacts =
    DirtyTreeFacts(
      ownLogPresent = false,
      skipBranch = false,
      keepChanges = false,
      dirtyCount = dirtyCount
    )

  /** A terminal answering `answers` in turn, then the end of input. */
  private class FakeTerminal(interactive: Boolean, answers: String*):
    val probes = new AtomicInteger(0)
    val questions = new ConcurrentLinkedQueue[String]()
    private val pending = new ConcurrentLinkedQueue[String](answers.asJava)
    given Terminal = Terminal(
      () => { val _ = probes.incrementAndGet(); interactive },
      question => { val _ = questions.add(question); Option(pending.poll()) }
    )

    def asks: Int = questions.size

  test("off a terminal, a fresh dirty run stashes without asking"):
    val t = FakeTerminal(interactive = false, "2")
    import t.given
    assertEquals(
      DirtyTreePolicy.decide(fresh(dirtyCount = 3)),
      DirtyTreeChoice.Stash
    )
    assertEquals(t.asks, 0, "a headless run must never prompt")

  test(
    "an existing progress log stashes without asking, or even probing for a terminal"
  ):
    val t = FakeTerminal(interactive = true, "2")
    import t.given
    val choice =
      DirtyTreePolicy.decide(fresh(dirtyCount = 2).copy(ownLogPresent = true))
    assertEquals(choice, DirtyTreeChoice.Stash)
    assertEquals(t.asks, 0, "an existing log is already decided")
    assertEquals(
      t.probes.get(),
      0,
      "a decided case must not spawn the tty probe"
    )

  test("--skip-branch keeps a fresh dirty tree without asking"):
    val t = FakeTerminal(interactive = true, "1")
    import t.given
    val choice =
      DirtyTreePolicy.decide(fresh(dirtyCount = 1).copy(skipBranch = true))
    assertEquals(choice, DirtyTreeChoice.Keep)
    assertEquals(t.asks, 0, "the flag already answered the question")

  test("--keep-changes keeps a fresh dirty tree without asking"):
    val t = FakeTerminal(interactive = true, "1")
    import t.given
    val choice =
      DirtyTreePolicy.decide(fresh(dirtyCount = 1).copy(keepChanges = true))
    assertEquals(choice, DirtyTreeChoice.Keep)
    assertEquals(t.asks, 0, "the flag already answered the question")

  test("a clean tree is never asked about"):
    val t = FakeTerminal(interactive = true, "3")
    import t.given
    assertEquals(
      DirtyTreePolicy.decide(fresh(dirtyCount = 0)),
      DirtyTreeChoice.Stash
    )
    assertEquals(t.asks, 0, "there is nothing to decide about")

  test("on a terminal, a fresh dirty run returns the user's answer"):
    val t = FakeTerminal(interactive = true, "2")
    import t.given
    assertEquals(
      DirtyTreePolicy.decide(fresh(dirtyCount = 1)),
      DirtyTreeChoice.Keep
    )

  test("the menu names the dirty-file count and all three options"):
    val t = FakeTerminal(interactive = true, "2")
    import t.given
    val _ = DirtyTreePolicy.decide(fresh(dirtyCount = 7))
    val menu = t.questions.asScala.mkString
    assert(menu.contains("7 uncommitted/untracked file(s)"), menu)
    assert(
      menu.contains("1)") && menu.contains("2)") && menu.contains("3)"),
      s"all three options must be offered: $menu"
    )
    assert(
      menu.contains("kept changes to tracked files are lost"),
      s"the keep option must warn about the failure-teardown data loss: $menu"
    )

  test(
    "an unrecognized answer is asked again, then the next valid one honored"
  ):
    val t = FakeTerminal(interactive = true, "keep", "2")
    import t.given
    assertEquals(
      DirtyTreePolicy.decide(fresh(dirtyCount = 1)),
      DirtyTreeChoice.Keep
    )
    val reask = t.questions.asScala.toList.last
    assert(
      reask.contains("unrecognized answer"),
      s"the re-ask must say why it is asking again: $reask"
    )

  test("the menu reads 1 as stash, 2 as keep, and 3 as abort"):
    assertEquals(DirtyTreePolicy.parse(Some("1")), Some(DirtyTreeChoice.Stash))
    assertEquals(DirtyTreePolicy.parse(Some("2")), Some(DirtyTreeChoice.Keep))
    assertEquals(DirtyTreePolicy.parse(Some("3")), Some(DirtyTreeChoice.Abort))

  test("an empty or absent answer falls back to stashing"):
    assertEquals(DirtyTreePolicy.parse(Some("")), Some(DirtyTreeChoice.Stash))
    assertEquals(DirtyTreePolicy.parse(None), Some(DirtyTreeChoice.Stash))

  test("an unrecognized answer is invalid, not a silent stash"):
    assertEquals(DirtyTreePolicy.parse(Some("keep")), None)
    assertEquals(DirtyTreePolicy.parse(Some("22")), None)
