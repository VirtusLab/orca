package orca.backend.antigravity

import orca.testkit.Effects.given
import orca.backend.SupervisedBackend
import orca.agents.{
  AgentConfig,
  BackendTag,
  SessionId,
  ToolSet,
  TurnDispatch,
  WireSessionId
}
import orca.subprocess.{
  CliResult,
  FakePipedCliProcess,
  SpawnStubCliRunner,
  StubCliRunner
}
import orca.testkit.{OpenTurn, TempDirs}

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

  test("a turn closes agy's stdin after writing the prompt"):
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    SupervisedBackend.using(new AntigravityBackend(runner, TempDirs.dir())):
      backend =>
        val _ = backend.runAutonomous("list files", clientId, AgentConfig())
    assert(process.isStdinClosed)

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

  private def mcpConfig(workDir: os.Path): os.Path =
    workDir / ".agents" / "mcp_config.json"

  /** Opens an interactive turn and hands `inTurn` the workDir and the stdin
    * written, while the turn's resources are still held.
    */
  private def interactiveTurn(config: AgentConfig)(
      inTurn: (os.Path, String) => Unit
  ): os.Path =
    val workDir = TempDirs.dir()
    val process = successfulProcess()
    SupervisedBackend.using(
      new AntigravityBackend(new SpawnStubCliRunner(List(process)), workDir)
    ): backend =>
      val _ = OpenTurn.interactive(backend)(
        "q",
        clientId,
        displayPrompt = "q",
        config,
        outputSchema = None
      )
      inTurn(workDir, process.writes.mkString)
    workDir

  test("an interactive Full turn registers the orca MCP server"):
    val _ = interactiveTurn(AgentConfig(tools = ToolSet.Full)): (workDir, _) =>
      val config = os.read(mcpConfig(workDir))
      assert(config.contains("\"orca\":{\"url\":\"http://127.0.0.1:"), config)

  test("an interactive Full turn folds the ask_user hint into the prompt"):
    val _ = interactiveTurn(AgentConfig(tools = ToolSet.Full)): (_, stdin) =>
      assert(stdin.contains("`ask_user`"), stdin)

  test("the MCP registration is undone when the turn ends"):
    val workDir =
      interactiveTurn(AgentConfig(tools = ToolSet.Full))((_, _) => ())
    assert(!os.exists(workDir / ".agents"), os.list(workDir))

  test("an interactive ReadOnly turn cannot ask: no server, no hint"):
    val _ = interactiveTurn(AgentConfig(tools = ToolSet.ReadOnly)):
      (workDir, stdin) =>
        assert(!os.exists(mcpConfig(workDir)), os.list(workDir))
        assert(!stdin.contains("`ask_user`"), stdin)

  test("an autonomous turn registers no MCP server"):
    val workDir = TempDirs.dir()
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    SupervisedBackend.using(new AntigravityBackend(runner, workDir)): backend =>
      val _ = backend.runAutonomous("q", clientId, AgentConfig())
      assert(!os.exists(mcpConfig(workDir)), os.list(workDir))
