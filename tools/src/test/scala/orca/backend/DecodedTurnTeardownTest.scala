package orca.backend

import orca.effect.Host
import orca.testkit.Effects.given
import orca.testkit.Effects

import orca.AgentTurnFailed
import orca.agents.{BackendTag, WireSessionId}
import orca.events.{TurnDebit, Usage}
import orca.subprocess.{FakePipedCliProcess, OsProcCliRunner, PipedCliProcess}
import orca.testkit.ProcessProbe.{alive, awaitDead}

import ox.{Ox, supervised, timeout}

import scala.concurrent.duration.*

/** End-to-end teardown of a cancelled turn against a REAL agent process, which
  * is the only way to exercise the tree kill — every fake process has no
  * descendants, so the `destroyForciblyTree` default hides the wiring.
  */
class DecodedTurnTeardownTest extends munit.FunSuite:

  /** Minimal decoder that republishes each stdout line, so the test can read
    * the process's output through the [[LiveTurn]] surface (the reader fork
    * owns the pipe, so nothing else may read it), and settles on `done`.
    */
  private class LineEchoing
      extends LineDecoder[BackendTag.ClaudeCode.type, Unit]:
    def backendName: String = "fake"
    def terminalMessageNoun: String = "a settle"
    def init: Unit = ()
    def failedTurnDebit(state: Unit): TurnDebit = TurnDebit.Unobserved
    def line(
        state: Unit,
        line: String
    )(using Host): Step[BackendTag.ClaudeCode.type, Unit] =
      if line == "done" then
        Step.Settle(
          (),
          Nil,
          Settled.Succeeded(
            AgentResult(WireSessionId("s"), "", Usage.empty, model = None)
          )
        )
      else Step.continue((), TurnEvent.AssistantTextDelta(line))

  private def echo(
      process: PipedCliProcess,
      decoder: LineEchoing = new LineEchoing
  )(using Ox): LiveTurn[BackendTag.ClaudeCode.type] =
    DecodedTurn.start(
      StreamSource.fromProcess(process),
      DecodedTurnSpec(
        openingPrompt = None,
        outputSchema = None,
        askUser = AskUserChannel.Unavailable
      ),
      decoder
    )

  test("the default decoder surfaces stderr emitted by the shutdown signal"):
    supervised:
      val process = new FakePipedCliProcess():
        override def sendSigInt(): Unit =
          enqueueStderr("Aborting operation...")
          super.sendSigInt()
      val live = echo(process)
      process.enqueueStdout("done")
      val events = live.events.toList
      assertEquals(events, List(TurnEvent.Error("fake: Aborting operation...")))
      TurnEventConformance.assertGrammar(events, completedNormally = true)
      assert(live.awaitResult().isRight)

  test("cancel stops the source even when the caller is interrupted"):
    supervised:
      val process = new FakePipedCliProcess()
      try
        val live = echo(process)
        Thread.currentThread().interrupt()
        try live.cancel()
        catch case _: InterruptedException => ()
        finally
          val _ = Thread.interrupted()
        assert(!process.isAlive)
        assertEquals(process.sigIntCount, 1)
      finally process.destroyForciblyTree()

  test("settle stops the source when its shutdown notification is interrupted"):
    supervised:
      val process = new FakePipedCliProcess()
      val decoder = new LineEchoing:
        override def line(
            state: Unit,
            line: String
        ): Step[BackendTag.ClaudeCode.type, Unit] =
          val step = super.line(state, line)
          Thread.currentThread().interrupt()
          step
      try
        val live = echo(process, decoder)
        process.enqueueStdout("done")
        try
          val _ = timeout(10.seconds)(live.awaitResult())
          fail("expected the reader's shutdown notification to be interrupted")
        catch case _: InterruptedException => ()
        finally
          val _ = Thread.interrupted()
        assert(!process.isAlive)
        assertEquals(process.sigIntCount, 1)
      finally process.destroyForciblyTree()

  /** Runs `script` as the agent, whose first stdout line is a descendant's PID,
    * and hands `check` the turn and that PID.
    */
  private def withSpawned(script: String)(
      check: (LiveTurn[BackendTag.ClaudeCode.type], Long) => Unit
  ): Unit =
    supervised:
      val process = OsProcCliRunner.spawnPiped(
        Seq("bash", "-c", script),
        env = Map.empty,
        cwd = os.pwd
      )
      var spawnedPid = 0L
      try
        val live = echo(process)
        spawnedPid = live.events.next() match
          case TurnEvent.AssistantTextDelta(pid) => pid.trim.toLong
          case other => fail(s"expected the spawned PID, got: $other")
        check(live, spawnedPid)
      finally
        // A descendant this test failed to reap still holds a pipe open, so
        // without an unconditional kill the scope join would deadlock on the
        // reader instead of reporting the failed assertion.
        process.destroyForciblyTree()
        if spawnedPid > 0 then
          ProcessHandle
            .of(spawnedPid)
            .ifPresent(h => { val _ = h.destroyForcibly() })

  test("cancel kills work the agent process spawned, not just its own PID"):
    // Stands in for an agent that backgrounded a build: the `sleep` inherits
    // the stdout pipe, and `wait` keeps the shell alive until the SIGINT, so
    // the descendant is recorded by the signal-time snapshot. It is normally
    // NOT reachable by the time the forcible step runs — the shell dies within
    // milliseconds of the signal and the `sleep` is reparented to init.
    withSpawned("sleep 30 & echo $!; wait"): (live, pid) =>
      assert(alive(pid), "the spawned work should be running")
      live.cancel()
      assert(
        awaitDead(pid),
        "a cancelled turn must leave no surviving descendant"
      )

  /** The settle (`done`) SIGINTs the shell while its descendant is alive. */
  private def assertSettledTurnEnds(script: String): Unit =
    withSpawned(script): (live, pid) =>
      assert(timeout(10.seconds)(live.awaitResult()).isRight)
      assert(
        awaitDead(pid),
        "a settled turn must leave no surviving descendant"
      )

  test("a settled turn ends although a descendant holds stderr"):
    assertSettledTurnEnds("sleep 30 >/dev/null & echo $!; echo done; wait")

  test("a settled turn ends although a descendant holds stdout"):
    assertSettledTurnEnds("sleep 30 2>/dev/null & echo $!; echo done; wait")

  /** The root exits on its own, so its descendant is never signalled and the
    * tree kill cannot reach it. The `sleep 0.5` lets the reader block on the
    * pipe before the root exits.
    */
  private def assertUnsettledTurnEnds(script: String): Unit =
    withSpawned(script): (live, _) =>
      val _ = intercept[AgentTurnFailed](
        timeout(10.seconds)(live.awaitResult())
      )

  test("an unsettled turn ends although an orphan holds stdout"):
    assertUnsettledTurnEnds("sleep 30 2>/dev/null & echo $!; sleep 0.5")

  test("an unsettled turn ends although an orphan holds stderr"):
    assertUnsettledTurnEnds("sleep 30 >/dev/null & echo $!; sleep 0.5")
