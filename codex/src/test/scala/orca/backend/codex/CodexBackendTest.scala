package orca.backend.codex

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
import orca.{OrcaFlowException}
import orca.subprocess.{FakePipedCliProcess, SpawnStubCliRunner}
import orca.testkit.TempDirs

class CodexBackendTest extends munit.FunSuite:

  private def clientSid: SessionId[BackendTag.Codex.type] =
    SessionId[BackendTag.Codex.type]("00000000-0000-0000-0000-000000000000")

  private def withBackend[T](
      runner: SpawnStubCliRunner,
      workDir: os.Path = os.pwd
  )(
      body: ox.Ox ?=> CodexBackend => T
  ): T = SupervisedBackend.using(
    new CodexBackend(
      runner,
      sessionProbe = _ => false,
      workDir = workDir
    )
  )(
    body
  )

  private def successfulProcess(
      threadId: String = "thr-test",
      message: String = "hello world",
      inputTokens: Long = 10L,
      outputTokens: Long = 5L
  ): FakePipedCliProcess =
    val p = new FakePipedCliProcess()
    p.enqueueStdout(s"""{"type":"thread.started","thread_id":"$threadId"}""")
    p.enqueueStdout(s"""{"type":"turn.started"}""")
    p.enqueueStdout(
      s"""{"type":"item.completed","item":{"id":"item_0","type":"agent_message","text":"$message"}}"""
    )
    p.enqueueStdout(
      s"""{"type":"turn.completed","usage":{"input_tokens":$inputTokens,"output_tokens":$outputTokens,"cached_input_tokens":0,"reasoning_output_tokens":0}}"""
    )
    p.closeStdout()
    p.closeStderr()
    p.sendSigInt() // mark exited so waitForExit returns
    p

  test("runAutonomous parses thread id, last agent_message, and usage"):
    val runner = new SpawnStubCliRunner(
      List(successfulProcess("thr-42", "the answer", 100L, 25L))
    )
    withBackend(runner): backend =>
      val result =
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )
      // The result reports the WIRE (server-minted) id; the client→server
      // mapping lives in the registry so later calls resume without the caller
      // threading a new id back in.
      assertEquals(
        result.wireId,
        WireSessionId[BackendTag.Codex.type]("thr-42")
      )
      assertEquals(result.output, "the answer")
      assertEquals(result.usage.inputTokens, 100L)
      assertEquals(result.usage.outputTokens, 25L)

  test("runAutonomous surfaces the model id reported on thread.started"):
    val p = new FakePipedCliProcess()
    p.enqueueStdout(
      """{"type":"thread.started","thread_id":"thr-m","model":"gpt-5"}"""
    )
    p.enqueueStdout("""{"type":"turn.started"}""")
    p.enqueueStdout(
      """{"type":"item.completed","item":{"id":"i","type":"agent_message","text":"hi"}}"""
    )
    p.enqueueStdout(
      """{"type":"turn.completed","usage":{"input_tokens":1,"output_tokens":1,"cached_input_tokens":0,"reasoning_output_tokens":0}}"""
    )
    p.closeStdout()
    p.closeStderr()
    p.sendSigInt()
    withBackend(new SpawnStubCliRunner(List(p))): backend =>
      val result =
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )
      assertEquals(result.model, Some(Model("gpt-5")))

  test("runAutonomous throws when codex exits without turn.completed"):
    val p = new FakePipedCliProcess()
    p.enqueueStdout("""{"type":"thread.started","thread_id":"thr-x"}""")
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

  test("runAutonomous throws with the exit code when codex exits non-zero"):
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
        s"expected the exit code in the failure message; got: ${ex.getMessage}"
      )

  test("non-zero exit attaches buffered stderr to the exception message"):
    val p = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(7)
    p.enqueueStderr("Error: thread/resume failed: not found")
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
        ex.getMessage.contains("thread/resume failed: not found"),
        s"expected stderr in the exception; got: ${ex.getMessage}"
      )

  test("`Reading additional input from stdin` stderr noise is filtered"):
    val p = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(7)
    p.enqueueStderr("Reading additional input from stdin")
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
        !ex.getMessage.contains("Reading additional input from stdin"),
        s"filtered noise leaked into the exception: ${ex.getMessage}"
      )

  test("systemPrompt is folded into the user prompt as a preamble"):
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    withBackend(runner): backend =>
      val _ = backend.runAutonomous(
        "list files",
        clientSid,
        AgentConfig().copy(systemPrompt = Some("be terse"))
      )
      val finalPrompt = process.writes.mkString("\n")
      assert(finalPrompt.contains("be terse"))
      assert(finalPrompt.contains("list files"))

  test(
    "second runAutonomous call with the same client id resumes the mapped server thread"
  ):
    val runner = new SpawnStubCliRunner(
      List(
        successfulProcess("thr-server-1"),
        successfulProcess("thr-server-1")
      )
    )
    withBackend(runner): backend =>
      val _ =
        backend.runAutonomous("first", clientSid, AgentConfig())
      val _ =
        backend.runAutonomous("again", clientSid, AgentConfig())
      val firstArgs = runner.calls(0)
      val secondArgs = runner.calls(1)
      assert(!firstArgs.contains("resume"), firstArgs)
      // Second call resumes the server id learned from the first call's
      // thread.started.
      assert(secondArgs.contains("resume"), secondArgs)
      assert(secondArgs.contains("thr-server-1"), secondArgs)

  // Linux caps one argv string at 128 KiB (MAX_ARG_STRLEN), so a large prompt
  // (a review diff) must go over stdin, not argv.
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
      process.writes.mkString("\n").contains(oversizedPrompt),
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
    val resumed = successfulProcess("thr-server-1")
    val runner = new SpawnStubCliRunner(
      List(successfulProcess("thr-server-1"), resumed)
    )
    withBackend(runner): backend =>
      val _ = backend.runAutonomous("first", clientSid, AgentConfig())
      val _ = backend.runAutonomous(oversizedPrompt, clientSid, AgentConfig())
      val args = runner.calls(1)
      assert(args.contains("resume"), args.take(10))
      assertPromptSentOverStdin(args, resumed)

  test("a prompt write codex exited before reading still reports the exit"):
    val p = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(1)
      override def writeLine(line: String)(using Processes): Unit =
        throw new java.io.IOException("Broken pipe")
    p.enqueueStderr("error: unexpected argument '--no-such-flag' found")
    p.closeStdout()
    p.closeStderr()
    withBackend(new SpawnStubCliRunner(List(p))): backend =>
      val ex = intercept[OrcaFlowException]:
        backend.runAutonomous("q", clientSid, AgentConfig())
      assert(
        ex.getMessage.contains("unexpected argument '--no-such-flag'") &&
          !ex.getMessage.contains("Broken pipe"),
        s"expected codex's stderr, not the pipe error; got: ${ex.getMessage}"
      )

  test("a stdin close codex exited before still reports codex's stderr"):
    val p = new FakePipedCliProcess(initiallyAlive = false):
      override def tryExitCode(using Processes): Option[Int] = Some(1)
      override def closeStdin()(using Processes): Unit =
        throw new java.io.IOException("Stream closed")
    p.enqueueStderr("error: unexpected argument '--no-such-flag' found")
    p.closeStdout()
    p.closeStderr()
    withBackend(new SpawnStubCliRunner(List(p))): backend =>
      val ex = intercept[OrcaFlowException]:
        backend.runAutonomous("q", clientSid, AgentConfig())
      assert(
        ex.getMessage.contains("unexpected argument '--no-such-flag'") &&
          !ex.getMessage.contains("Stream closed"),
        s"expected codex's stderr, not the stdin error; got: ${ex.getMessage}"
      )

  // Both halves of a resumed read-only turn's restriction, on the wire: the
  // re-applied sandbox (without which the turn would inherit whatever its
  // session was created with) and the prompt rule that backs it up.
  test(
    "a resumed read-only turn re-applies the sandbox and the read-only rule"
  ):
    val resumed = successfulProcess("thr-server-1")
    val runner = new SpawnStubCliRunner(
      List(successfulProcess("thr-server-1"), resumed)
    )
    withBackend(runner): backend =>
      val readOnly = AgentConfig(tools = ToolSet.ReadOnly)
      val _ = backend.runAutonomous("first", clientSid, readOnly)
      val _ = backend.runAutonomous("again", clientSid, readOnly)
      val resumedArgs = runner.calls(1)
      // Asserted here rather than relied on from the resume test above, so this
      // one still fails if the second call stops being a resume.
      assert(resumedArgs.contains("resume"), resumedArgs)
      assert(
        resumedArgs.containsSlice(Seq("-c", "sandbox_mode=\"read-only\"")),
        resumedArgs
      )
      val resumedPrompt = resumed.writes.mkString("\n")
      assert(
        resumedPrompt.contains(SystemPromptComposer.ReadOnlyTurn),
        resumedPrompt
      )

  test(
    "registerSession after an interactive call lets a follow-up autonomous call resume"
  ):
    // Codex's server thread id is learned inside the turn drain, so the
    // framework registers the client→server mapping post-drain. Once
    // registered, a follow-up autonomous call resumes rather than starting a
    // fresh `exec`.
    val runner = new SpawnStubCliRunner(
      List(
        successfulProcess("thr-via-interactive"),
        successfulProcess("thr-via-interactive")
      )
    )
    withBackend(runner): backend =>
      // Simulate the post-interactive-drain registration; the integration path
      // is wired in AgentBackend.runInteractive.
      backend.sessions.register(
        clientSid,
        WireSessionId[BackendTag.Codex.type]("thr-via-interactive")
      )
      val _ =
        backend.runAutonomous("after", clientSid, AgentConfig())
      val args = runner.calls.head
      assert(args.contains("resume"), args)
      assert(args.contains("thr-via-interactive"), args)

  test("distinct client ids both start fresh — no cross-client mapping"):
    val runner = new SpawnStubCliRunner(
      List(
        successfulProcess("thr-server-A"),
        successfulProcess("thr-server-B")
      )
    )
    withBackend(runner): backend =>
      val sidA =
        SessionId[BackendTag.Codex.type]("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
      val sidB =
        SessionId[BackendTag.Codex.type]("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
      val _ = backend.runAutonomous("for A", sidA, AgentConfig())
      val _ = backend.runAutonomous("for B", sidB, AgentConfig())
      val secondArgs = runner.calls(1)
      assert(
        !secondArgs.contains("resume"),
        s"second call with a new client id must NOT resume; got: $secondArgs"
      )

  /** Pulls the `--output-schema <path>` value out of a recorded argv, as an
    * `os.Path`. Fails the test if the flag isn't present.
    */
  private def schemaPathFrom(args: Seq[String]): os.Path =
    os.Path(
      args
        .zip(args.tail)
        .collectFirst { case ("--output-schema", v) => v }
        .getOrElse(fail(s"--output-schema not found in: $args"))
    )

  test(
    "runAutonomous writes the output schema to a temp file outside workDir, and removes it once the turn ends"
  ):
    // The schema file must live OUTSIDE workDir — a workDir-relative path would
    // race the parallel reviewer fan-out and get swept into the flow's
    // `git add -A` — and must not survive the call, or long flows would
    // accumulate orphan schema files.
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    val workDir = TempDirs.dir()
    withBackend(runner, workDir = workDir): backend =>
      val _ = backend.runAutonomous(
        "q",
        clientSid,
        AgentConfig(),
        outputSchema = Some("""{"type":"object"}""")
      )
      val schemaFile = schemaPathFrom(runner.calls.head)
      assert(
        !schemaFile.startsWith(workDir),
        s"schema file must live outside workDir; got: $schemaFile"
      )
      assert(
        schemaFile.last.startsWith("orca-codex-schema-"),
        s"expected the orca-codex-schema- temp-file prefix; got: $schemaFile"
      )
      assertEquals(
        os.list(workDir).toList,
        Nil,
        "nothing should be written under workDir for a structured call"
      )
      // runAutonomous's turn scope has ended by the time it returns.
      assert(
        !os.exists(schemaFile),
        "schema temp file should be deleted once the turn ends"
      )

  test(
    "two structured autonomous calls each get their own schema file (no race on a shared path)"
  ):
    val runner = new SpawnStubCliRunner(
      List(successfulProcess("thr-1"), successfulProcess("thr-2"))
    )
    withBackend(runner): backend =>
      val schema = Some("""{"type":"object"}""")
      val sidA =
        SessionId[BackendTag.Codex.type]("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
      val sidB =
        SessionId[BackendTag.Codex.type]("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
      val _ = backend.runAutonomous(
        "a",
        sidA,
        AgentConfig(),
        outputSchema = schema
      )
      val _ = backend.runAutonomous(
        "b",
        sidB,
        AgentConfig(),
        outputSchema = schema
      )
      val schemaFileA = schemaPathFrom(runner.calls(0))
      val schemaFileB = schemaPathFrom(runner.calls(1))
      assert(
        schemaFileA != schemaFileB,
        s"concurrent/successive structured calls must not share a schema path; got: $schemaFileA and $schemaFileB"
      )

  test(
    "runAutonomous does NOT pass -c mcp_servers (autonomous skips the bridge)"
  ):
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    withBackend(runner): backend =>
      val _ =
        backend.runAutonomous(
          "q",
          clientSid,
          AgentConfig()
        )
      val args = runner.calls.head
      assert(
        !args.exists(_.startsWith("mcp_servers.")),
        s"autonomous must not register an MCP server; got: $args"
      )

  test(
    "an interactive turn writes the output schema to a temp file outside the workdir"
  ):
    val runner = new SpawnStubCliRunner(List(successfulProcess()))
    val workDir = TempDirs.dir()
    withBackend(runner, workDir = workDir): backend =>
      val _ = OpenTurn.interactive(backend)(
        "q",
        clientSid,
        displayPrompt = "q",
        AgentConfig(),
        Some("""{"type":"object"}""")
      )
      // The turn scope is still open, so the file is still there to inspect.
      val schemaFile = schemaPathFrom(runner.calls.head)
      assert(
        !schemaFile.startsWith(workDir),
        s"schema file must live outside workDir; got: $schemaFile"
      )
      assert(os.exists(schemaFile))
      assertEquals(os.read(schemaFile), """{"type":"object"}""")
      assertEquals(os.list(workDir).toList, Nil)

  test("a read-only turn's user prompt is wrapped in the guidance envelope"):
    // codex has no --append-system-prompt, so the standing rules ride in the
    // user prompt — including on read-only turns, which compose no git rule.
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    withBackend(runner): backend =>
      val _ = backend.runAutonomous(
        "q",
        clientSid,
        AgentConfig(tools = ToolSet.ReadOnly)
      )
      val finalPrompt = process.writes.mkString("\n")
      assert(
        finalPrompt.contains(
          SystemPromptComposer.BackgroundWorkAbandonedAtTurnEnd
        ),
        finalPrompt
      )
      assert(finalPrompt.endsWith("q"), finalPrompt)

  test(
    "an interactive turn registers an MCP server and folds the ask_user hint"
  ):
    // Interactive mode stands up the ask_user bridge: codex sees the MCP server
    // via `-c mcp_servers.orca.url=…`, and the tool hint is folded into the
    // user prompt (codex has no --append-system-prompt).
    val process = successfulProcess()
    val runner = new SpawnStubCliRunner(List(process))
    withBackend(runner): backend =>
      val _ = OpenTurn.interactive(backend)(
        "q",
        clientSid,
        displayPrompt = "q",
        AgentConfig(),
        outputSchema = None
      )
      val args = runner.calls.head
      val mcpFlag = args.zip(args.tail).collectFirst {
        case ("-c", v) if v.startsWith("mcp_servers.orca.url=") => v
      }
      assert(
        mcpFlag.isDefined,
        s"interactive must register the orca MCP server; got: $args"
      )
      val finalPrompt = process.writes.mkString("\n")
      assert(
        finalPrompt.contains("ask_user"),
        s"final prompt should fold in the ask_user hint; got: $finalPrompt"
      )

  test(
    "an interactive turn with a systemPrompt folds BOTH it and the ask_user hint"
  ):
    // The (systemPrompt, askUserHint) combination is concat-prone; pin the
    // both-present case (the other three are covered by adjacent tests).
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
      val finalPrompt = process.writes.mkString("\n")
      assert(finalPrompt.contains("be terse"))
      assert(finalPrompt.contains("ask_user"))
      // The two pieces must be separated, not concatenated.
      val terseIdx = finalPrompt.indexOf("be terse")
      val askIdx = finalPrompt.indexOf("ask_user")
      assert(
        terseIdx < askIdx && askIdx - terseIdx > "be terse".length + 2,
        s"systemPrompt and ask_user hint should be separated; got: $finalPrompt"
      )

  test(
    "a rehydrated id resumes when the mapped SERVER id has a rollout file"
  ):
    // A rollout file is named with codex's SERVER id, never the client id.
    // dispatchFor resolves the client→server mapping and probes THAT id.
    val serverId = "test-session-id-123"
    val tmpSessions = TempDirs.dir()
    os.write(tmpSessions / s"rollout-2024-01-01-$serverId.jsonl", "")
    SupervisedBackend.using(
      new CodexBackend(
        new SpawnStubCliRunner(Nil),
        CodexBackend.rolloutProbe(tmpSessions),
        workDir = os.pwd
      )
    ): backend =>
      backend.sessions.rehydrate(
        clientSid,
        WireSessionId[BackendTag.Codex.type](serverId)
      )
      assertEquals(
        backend.sessions.dispatchFor(clientSid).asTurnDispatch,
        TurnDispatch.Resumed
      )

  test("an unmapped client id opens fresh without probing"):
    // No registration: the client id resolves to no server id, so the probe
    // never runs even if a rollout file is named with the client id.
    val tmpSessions = TempDirs.dir()
    os.write(
      tmpSessions / s"rollout-2024-01-01-${SessionId.value(clientSid)}.jsonl",
      ""
    )
    SupervisedBackend.using(
      new CodexBackend(
        new SpawnStubCliRunner(Nil),
        CodexBackend.rolloutProbe(tmpSessions),
        workDir = os.pwd
      )
    ): backend =>
      assertEquals(
        backend.sessions.dispatchFor(clientSid).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test("a rehydrated id opens fresh when no matching file exists"):
    val tmpSessions = TempDirs.dir()
    SupervisedBackend.using(
      new CodexBackend(
        new SpawnStubCliRunner(Nil),
        CodexBackend.rolloutProbe(tmpSessions),
        workDir = os.pwd
      )
    ): backend =>
      backend.sessions.rehydrate(
        clientSid,
        WireSessionId[BackendTag.Codex.type]("thr-server-1")
      )
      assertEquals(
        backend.sessions.dispatchFor(clientSid).asTurnDispatch,
        TurnDispatch.Fresh
      )

  test("a rehydrated id opens fresh when the sessions dir is absent"):
    val missing = TempDirs.dir() / "no-such-sessions"
    SupervisedBackend.using(
      new CodexBackend(
        new SpawnStubCliRunner(Nil),
        CodexBackend.rolloutProbe(missing),
        workDir = os.pwd
      )
    ): backend =>
      backend.sessions.rehydrate(
        clientSid,
        WireSessionId[BackendTag.Codex.type]("thr-server-1")
      )
      assertEquals(
        backend.sessions.dispatchFor(clientSid).asTurnDispatch,
        TurnDispatch.Fresh
      )
