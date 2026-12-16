package orca.backend.antigravity

import orca.testkit.Effects.given
import orca.backend.SupervisedBackend
import orca.agents.{
  AgentConfig,
  BackendTag,
  SessionId,
  TurnDispatch,
  WireSessionId
}
import orca.subprocess.{
  CliResult,
  FakePipedCliProcess,
  SpawnStubCliRunner,
  StubCliRunner
}
import orca.testkit.TempDirs

class AntigravityBackendTest extends munit.FunSuite:

  private type B = BackendTag.Antigravity.type

  private val clientId: SessionId[B] =
    SessionId[B]("00000000-0000-0000-0000-000000000000")
  private val wireId: WireSessionId[B] = WireSessionId[B]("conv-1")

  private def successfulProcess(): FakePipedCliProcess =
    val p = new FakePipedCliProcess()
    p.enqueueStdout(
      """{"event":"init","conversation_id":"conv-1","init":{"cwd":"/work"}}"""
    )
    p.enqueueStdout(
      """{"event":"step_update","step_update":{"conversation_id":"conv-1","step_index":1,"state":"DONE","step_type":"agent_response","text_delta":"ok"}}"""
    )
    p.enqueueStdout(
      """{"event":"result","result":{"conversation_id":"conv-1","status":"SUCCESS","response":"ok"}}"""
    )
    p.closeStdout()
    p.closeStderr()
    p.sendSigInt()
    p

  private def listing(ids: String*): String =
    ("Saved conversations: 1 (total 0.5 MB)" :: "" ::
      "ID  SIZE  MODIFIED  STATUS  TITLE" ::
      ids.map(id => s"$id  576.0 KB  2026-12-16 16:12  idle  title").toList)
      .mkString("\n")

  test("a fresh turn writes the folded prompt to stdin and passes no id"):
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    SupervisedBackend.using(new AntigravityBackend(runner, TempDirs.dir())):
      backend =>
        val _ = backend.runAutonomous(
          "list files",
          clientId,
          AgentConfig(systemPrompt = Some("be terse"))
        )
    assert(!runner.calls.head.contains("--conversation"), runner.calls.head)
    val stdin = process.writes.mkString
    assert(stdin.contains("be terse") && stdin.contains("list files"), stdin)

  test("a registered session resumes with --conversation <wire id>"):
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    SupervisedBackend.using(new AntigravityBackend(runner, TempDirs.dir())):
      backend =>
        backend.sessions.register(clientId, wireId)
        val _ = backend.runAutonomous("again", clientId, AgentConfig())
    assert(
      runner.calls.head.containsSlice(Seq("--conversation", "conv-1")),
      runner.calls.head
    )

  test("a rehydrated id the conversation list names resumes"):
    val stub = new StubCliRunner(CliResult(0, listing("conv-1"), ""))
    SupervisedBackend.using(new AntigravityBackend(stub, os.pwd)): backend =>
      backend.sessions.rehydrate(clientId, wireId)
      assertEquals(
        backend.sessions.dispatchFor(clientId).asTurnDispatch,
        TurnDispatch.Resumed
      )
    assertEquals(
      stub.calls.head.args,
      List("agy", "conversations", "list", "--limit", "0")
    )

  test("a rehydrated id missing from the conversation list opens fresh"):
    val stub = new StubCliRunner(CliResult(0, listing("conv-10"), ""))
    SupervisedBackend.using(new AntigravityBackend(stub, os.pwd)): backend =>
      backend.sessions.rehydrate(clientId, wireId)
      assertEquals(
        backend.sessions.dispatchFor(clientId).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test("a rehydrated id opens fresh when the listing exits non-zero"):
    val stub = new StubCliRunner(CliResult(1, listing("conv-1"), ""))
    SupervisedBackend.using(new AntigravityBackend(stub, os.pwd)): backend =>
      backend.sessions.rehydrate(clientId, wireId)
      assertEquals(
        backend.sessions.dispatchFor(clientId).asTurnDispatch,
        TurnDispatch.Fresh
      )
