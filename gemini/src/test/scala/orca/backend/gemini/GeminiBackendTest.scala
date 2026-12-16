package orca.backend.gemini

import orca.testkit.Effects.given
import orca.effect.Processes
import orca.testkit.{Effects, OpenTurn}
import orca.backend.{SupervisedBackend, SystemPromptComposer}
import orca.agents.{
  TurnDispatch,
  BackendTag,
  AgentConfig,
  Model,
  SessionId,
  ToolSet,
  WireSessionId
}
import orca.OrcaFlowException
import orca.subprocess.{
  CliResult,
  FakePipedCliProcess,
  SpawnStubCliRunner,
  StubCliRunner
}
import orca.testkit.TempDirs

class GeminiBackendTest extends munit.FunSuite:

  private def clientSid: SessionId[BackendTag.Gemini.type] =
    SessionId[BackendTag.Gemini.type]("00000000-0000-0000-0000-000000000000")

  private def withBackend[T](
      runner: SpawnStubCliRunner,
      workDir: os.Path = TempDirs.dir()
  )(
      body: ox.Ox ?=> GeminiBackend => T
  ): T = SupervisedBackend.using(
    new GeminiBackend(
      runner,
      workDir = workDir
    )
  )(
    body
  )

  private def successfulProcess(
      sessionId: String = "sess-test",
      message: String = "hello world",
      inputTokens: Long = 10L,
      outputTokens: Long = 5L,
      model: Option[String] = None
  ): FakePipedCliProcess =
    val p = new FakePipedCliProcess()
    val modelField = model.map(m => s""","model":"$m"""").getOrElse("")
    p.enqueueStdout(
      s"""{"type":"init","session_id":"$sessionId"$modelField}"""
    )
    p.enqueueStdout(
      s"""{"type":"message","role":"assistant","content":"$message"}"""
    )
    p.enqueueStdout(
      s"""{"type":"result","status":"success","stats":{"input_tokens":$inputTokens,"output_tokens":$outputTokens}}"""
    )
    p.closeStdout()
    p.closeStderr()
    p.sendSigInt() // mark exited so waitForExit returns
    p

  /** The stdin prompt a `ToolSet.ReadOnly` autonomous turn spawns with. */
  private def readOnlyPrompt(): String =
    val process = successfulProcess()
    withBackend(new SpawnStubCliRunner(List(process))): backend =>
      val _ = backend.runAutonomous(
        "q",
        clientSid,
        AgentConfig(tools = ToolSet.ReadOnly)
      )
    stdinPrompt(process)

  private def stdinPrompt(process: FakePipedCliProcess): String =
    process.writes.mkString("\n")

  test("a read-only turn's prompt is wrapped in the guidance envelope"):
    // gemini has no --append-system-prompt, so the standing rules ride in the
    // user prompt — including on read-only turns, which compose no git rule.
    val finalPrompt = readOnlyPrompt()
    assert(
      finalPrompt.contains(
        SystemPromptComposer.BackgroundWorkAbandonedAtTurnEnd
      ),
      finalPrompt
    )
    assert(finalPrompt.endsWith("q"), finalPrompt)

  test("a read-only turn's prompt carries the read-only rule"):
    // gemini's read-only cells are `PromptOnly`: this text is the whole
    // restriction, so it has to reach the wire.
    val finalPrompt = readOnlyPrompt()
    assert(
      finalPrompt.contains(SystemPromptComposer.ReadOnlyTurn),
      finalPrompt
    )

  test("runAutonomous parses session id, assistant content, and usage"):
    val runner = new SpawnStubCliRunner(
      List(successfulProcess("sess-42", "the answer", 100L, 25L))
    )
    withBackend(runner): backend =>
      val result =
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )
      // The result reports the WIRE id — the server-minted sess-42 — while the
      // client→server mapping is recorded in the registry so subsequent calls
      // resume it.
      assertEquals(
        result.wireId,
        WireSessionId[BackendTag.Gemini.type]("sess-42")
      )
      assertEquals(result.output, "the answer")
      assertEquals(result.usage.inputTokens, 100L)
      assertEquals(result.usage.outputTokens, 25L)

  test("runAutonomous surfaces the model id reported on init"):
    val runner =
      new SpawnStubCliRunner(
        List(successfulProcess(model = Some("gemini-2.5-pro")))
      )
    withBackend(runner): backend =>
      val result =
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )
      assertEquals(result.model, Some(Model("gemini-2.5-pro")))

  test("runAutonomous throws when gemini exits without a result event"):
    val p = new FakePipedCliProcess()
    p.enqueueStdout("""{"type":"init","session_id":"s"}""")
    p.closeStdout()
    p.closeStderr()
    p.sendSigInt()
    withBackend(new SpawnStubCliRunner(List(p))): backend =>
      intercept[OrcaFlowException]:
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )

  test("runAutonomous throws with the exit code when gemini exits non-zero"):
    val p = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(7)
    p.closeStdout()
    p.closeStderr()
    withBackend(new SpawnStubCliRunner(List(p))): backend =>
      val ex = intercept[OrcaFlowException]:
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )
      assert(
        ex.getMessage.contains("exited with code 7"),
        s"expected the exit code in the message; got: ${ex.getMessage}"
      )

  test("non-zero exit attaches buffered stderr to the exception message"):
    val p = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(7)
    p.enqueueStderr("Error: resume failed: session not found")
    p.closeStdout()
    p.closeStderr()
    withBackend(new SpawnStubCliRunner(List(p))): backend =>
      val ex = intercept[OrcaFlowException]:
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )
      assert(
        ex.getMessage.contains("resume failed: session not found"),
        s"expected stderr in the exception; got: ${ex.getMessage}"
      )

  test("systemPrompt is folded into the user prompt as a preamble"):
    val process = successfulProcess()
    withBackend(new SpawnStubCliRunner(List(process))): backend =>
      val _ = backend.runAutonomous(
        "list files",
        clientSid,
        AgentConfig().copy(systemPrompt = Some("be terse"))
      )
      val finalPrompt = stdinPrompt(process)
      assert(finalPrompt.contains("be terse"))
      assert(finalPrompt.contains("list files"))

  test("a second call with the same client id resumes the mapped session"):
    val runner = new SpawnStubCliRunner(
      List(
        successfulProcess("sess-server-1"),
        successfulProcess("sess-server-1")
      )
    )
    withBackend(runner): backend =>
      val _ =
        backend.runAutonomous("first", clientSid, AgentConfig())
      val _ =
        backend.runAutonomous("again", clientSid, AgentConfig())
      val firstArgs = runner.calls(0)
      val secondArgs = runner.calls(1)
      assert(!firstArgs.contains("--resume"), firstArgs.toString)
      assert(secondArgs.contains("--resume"), secondArgs.toString)
      assert(secondArgs.contains("sess-server-1"), secondArgs.toString)

  private val oversizedPrompt = "large prompt " + ("x" * 140000)

  private def assertPromptSentOverStdin(
      args: Seq[String],
      process: FakePipedCliProcess
  ): Unit =
    assert(
      !args.exists(_.contains(oversizedPrompt)),
      "the prompt must not be passed as an argv element"
    )
    assert(
      stdinPrompt(process).contains(oversizedPrompt),
      "the prompt must be written to stdin"
    )
    assert(process.isStdinClosed, "stdin must be closed after the prompt")

  test("a fresh turn sends an oversized prompt over stdin"):
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    withBackend(runner): backend =>
      val _ = backend.runAutonomous(oversizedPrompt, clientSid, AgentConfig())
      assertPromptSentOverStdin(runner.calls.head, process)

  test("a resumed turn sends an oversized prompt over stdin"):
    val resumed = successfulProcess("sess-server-1")
    val runner = new SpawnStubCliRunner(
      List(successfulProcess("sess-server-1"), resumed)
    )
    withBackend(runner): backend =>
      val _ = backend.runAutonomous("first", clientSid, AgentConfig())
      val _ = backend.runAutonomous(oversizedPrompt, clientSid, AgentConfig())
      val args = runner.calls(1)
      assert(args.contains("--resume"), args.toString.take(300))
      assertPromptSentOverStdin(args, resumed)

  test("a prompt over gemini's stdin limit fails before spawning"):
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    withBackend(runner): backend =>
      val ex = intercept[OrcaFlowException]:
        backend.runAutonomous(
          "x" * GeminiBackend.MaxStdinBytes,
          clientSid,
          AgentConfig()
        )
      assert(ex.getMessage.contains("stdin"), ex.getMessage)
    assert(runner.calls.isEmpty, runner.calls.size)

  test("a prompt write gemini exited before reading still reports the exit"):
    val p = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(1)
      override def writeLine(line: String)(using Processes): Unit =
        throw new java.io.IOException("Broken pipe")
    p.enqueueStderr("Unknown arguments: no-such-flag")
    p.closeStdout()
    p.closeStderr()
    withBackend(new SpawnStubCliRunner(List(p))): backend =>
      val ex = intercept[OrcaFlowException]:
        backend.runAutonomous("q", clientSid, AgentConfig())
      assert(
        ex.getMessage.contains("Unknown arguments: no-such-flag"),
        s"expected stderr in the exception; got: ${ex.getMessage}"
      )

  test("registerSession lets a follow-up autonomous call resume"):
    val runner = new SpawnStubCliRunner(List(successfulProcess("sess-via-int")))
    withBackend(runner): backend =>
      backend.sessions.register(
        clientSid,
        WireSessionId[BackendTag.Gemini.type]("sess-via-int")
      )
      val _ =
        backend.runAutonomous(
          "after",
          clientSid,
          AgentConfig()
        )
      val args = runner.calls.head
      assert(args.contains("--resume"), args.toString)
      assert(args.contains("sess-via-int"), args.toString)

  test("distinct client ids both start fresh — no cross-client mapping"):
    val runner = new SpawnStubCliRunner(
      List(successfulProcess("sess-A"), successfulProcess("sess-B"))
    )
    withBackend(runner): backend =>
      val sidA = SessionId[BackendTag.Gemini.type]("aaaaaaaa")
      val sidB = SessionId[BackendTag.Gemini.type]("bbbbbbbb")
      val _ = backend.runAutonomous("for A", sidA, AgentConfig())
      val _ = backend.runAutonomous("for B", sidB, AgentConfig())
      assert(
        !runner.calls(1).contains("--resume"),
        s"second call with a new client id must NOT resume; got: ${runner.calls(1)}"
      )

  test(
    "runAutonomous does NOT register an MCP server (autonomous skips bridge)"
  ):
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    val workDir = TempDirs.dir()
    withBackend(runner, workDir = workDir): backend =>
      val _ =
        backend.runAutonomous("q", clientSid, AgentConfig())
      assert(
        !os.exists(workDir / ".gemini" / "settings.json"),
        "autonomous must not write a .gemini/settings.json"
      )

  test(
    "an interactive turn registers the orca MCP server and folds the ask_user hint"
  ):
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    val workDir = TempDirs.dir()
    withBackend(runner, workDir = workDir): backend =>
      val _ = OpenTurn.interactive(backend)(
        "q",
        clientSid,
        displayPrompt = "q",
        AgentConfig(),
        outputSchema = None
      )
      val settings = workDir / ".gemini" / "settings.json"
      assert(os.exists(settings), "interactive must register an MCP server")
      assert(
        os.read(settings).contains("orca"),
        s"expected the orca server in settings.json; got: ${os.read(settings)}"
      )
      val finalPrompt = stdinPrompt(process)
      assert(
        finalPrompt.contains("ask_user"),
        s"final prompt should fold in the ask_user hint; got: $finalPrompt"
      )

  test("the settings.json registration is undone when the turn ends"):
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    val workDir = TempDirs.dir()
    withBackend(runner, workDir = workDir): backend =>
      val _ = OpenTurn.interactive(backend)(
        "q",
        clientSid,
        displayPrompt = "q",
        AgentConfig(),
        outputSchema = None
      )
    assert(!os.exists(workDir / ".gemini"), os.list(workDir))

  test(
    "an interactive turn with a systemPrompt folds BOTH it and the ask_user hint"
  ):
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    withBackend(runner): backend =>
      val _ = OpenTurn.interactive(backend)(
        "list files",
        clientSid,
        displayPrompt = "list files",
        AgentConfig().copy(systemPrompt = Some("be terse")),
        outputSchema = None
      )
      val finalPrompt = stdinPrompt(process)
      assert(finalPrompt.contains("be terse"))
      assert(finalPrompt.contains("ask_user"))
      assert(finalPrompt.contains("list files"))

  // dispatchFor probes the SERVER id, not the client id: it resolves the
  // client→server mapping first (gemini mints its own id), then scans
  // `--list-sessions` for that server id. `rehydrate` seeds the map.

  private val clientForProbe = SessionId[BackendTag.Gemini.type]("client-uuid")
  private val serverForProbe =
    WireSessionId[BackendTag.Gemini.type]("sess-abc-123")

  test(
    "dispatch probes the SERVER id: resumes when it appears in --list-sessions"
  ):
    // clientForProbe ("client-uuid") and serverForProbe ("sess-abc-123") are
    // distinct. The stub stdout contains the server id but NOT the client id, so
    // the returned `true` can only be explained by the code scanning for the
    // server id. A bug that scanned for the client id would return `false`
    // (client id absent from stdout) and the `assert` below would fail.
    val listOutput = "sess-abc-123  2024-01-01T00:00:00"
    // Sanity: ensure client and server ids are truly distinct in the output.
    assert(
      !listOutput.contains(clientForProbe.value),
      "test invariant: --list-sessions stdout must NOT contain the client id"
    )
    val stub = new StubCliRunner(CliResult(0, listOutput, ""))
    SupervisedBackend.using(
      new GeminiBackend(stub, os.pwd)
    ): backend =>
      backend.sessions.rehydrate(clientForProbe, serverForProbe)
      assertEquals(
        backend.sessions.dispatchFor(clientForProbe).asTurnDispatch,
        TurnDispatch.Resumed
      )
      // Verify the probe used the correct command.
      val probeArgs = stub.calls.head.args
      assertEquals(
        probeArgs,
        List("gemini", "--list-sessions"),
        s"the probe must invoke exactly `gemini --list-sessions`; got: $probeArgs"
      )

  test("the probe lists sessions in the backend's workDir"):
    // gemini keeps sessions per project directory, so a probe run elsewhere
    // (the process cwd, under `--worktree`) cannot see the flow's sessions.
    val workDir = TempDirs.dir()
    val stub = new StubCliRunner(CliResult(0, serverForProbe.value, ""))
    SupervisedBackend.using(
      new GeminiBackend(stub, workDir)
    ): backend =>
      backend.sessions.rehydrate(clientForProbe, serverForProbe)
      val _ = backend.sessions.dispatchFor(clientForProbe)
      assertEquals(stub.calls.map(_.cwd), List(workDir))

  test(
    "an unmapped client id opens fresh without probing"
  ):
    // No mapping: the client id maps to nothing, so the probe must not
    // run (and must not pass the client id to --list-sessions).
    val stub =
      new StubCliRunner(CliResult(0, "client-uuid  2024-01-01T00:00:00", ""))
    SupervisedBackend.using(
      new GeminiBackend(stub, os.pwd)
    ): backend =>
      assertEquals(
        backend.sessions.dispatchFor(clientForProbe).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test(
    "a rehydrated id opens fresh when the server id is not in the output"
  ):
    val stub =
      new StubCliRunner(CliResult(0, "sess-other  2024-01-01T00:00:00", ""))
    SupervisedBackend.using(
      new GeminiBackend(stub, os.pwd)
    ): backend =>
      backend.sessions.rehydrate(clientForProbe, serverForProbe)
      assertEquals(
        backend.sessions.dispatchFor(clientForProbe).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test(
    "a rehydrated id opens fresh when gemini --list-sessions exits non-zero"
  ):
    val stub = new StubCliRunner(CliResult(1, "sess-abc-123", ""))
    SupervisedBackend.using(
      new GeminiBackend(stub, os.pwd)
    ): backend =>
      backend.sessions.rehydrate(clientForProbe, serverForProbe)
      assertEquals(
        backend.sessions.dispatchFor(clientForProbe).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test(
    "a rehydrated id opens fresh when the cli runner throws (verifies NonFatal catch)"
  ):
    val stub = new StubCliRunner():
      override def run(
          args: Seq[String],
          stdin: String,
          env: Map[String, String],
          cwd: os.Path
      )(using Processes): CliResult =
        throw new RuntimeException("binary not found")
    SupervisedBackend.using(
      new GeminiBackend(stub, os.pwd)
    ): backend =>
      backend.sessions.rehydrate(clientForProbe, serverForProbe)
      assertEquals(
        backend.sessions.dispatchFor(clientForProbe).asTurnDispatch,
        TurnDispatch.Fresh
      )
