package orca.backend.grok

import orca.agents.{
  AgentConfig,
  BackendTag,
  SessionId,
  StructuredOutputMode,
  ToolSet,
  onWire
}
import orca.backend.{Dispatch, ResumeOrigin, SupervisedBackend}
import orca.subprocess.{FakePipedCliProcess, SpawnStubCliRunner}
import orca.testkit.Effects.given
import orca.testkit.TempDirs

class GrokBackendTest extends munit.FunSuite:

  private val wire = "6f0f1234-5678-4abc-9def-000000000001"
  private val sid: SessionId[BackendTag.Grok.type] =
    SessionId[BackendTag.Grok.type](wire)

  private def successful: FakePipedCliProcess =
    val p = new FakePipedCliProcess()
    p.enqueueStdout(
      s"""{"type":"system","subtype":"init","session_id":"$wire","model":"grok-4.7"}"""
    )
    p.enqueueStdout(
      """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"OK"}]}}"""
    )
    p.enqueueStdout(
      """{"type":"result","subtype":"success","is_error":false,"result":"OK"}"""
    )
    p.closeStdout()
    p.closeStderr()
    p

  private def backend(
      cli: SpawnStubCliRunner,
      grokHome: os.Path = TempDirs.dir(),
      workDir: os.Path = TempDirs.dir()
  ): GrokBackend =
    new GrokBackend(cli, GrokBackend.sessionProbe(grokHome), workDir)

  /** What grok's agent host writes when it opens session `sid`. */
  private def agentHostSessionOnDisk(grokHome: os.Path): Unit =
    os.write(
      grokHome / "agent-host" / "sessions" / wire /
        "meta.json",
      "{}",
      createFolders = true
    )

  test("a fresh turn claims orca's id with -s and spawns in the workDir"):
    val workDir = TempDirs.dir()
    val cli = new SpawnStubCliRunner(List(successful))
    SupervisedBackend.using(backend(cli, workDir = workDir)): backend =>
      val result = backend.runAutonomous("seed", sid, AgentConfig())
      assertEquals(result.output, "OK")
      assert(cli.calls.head.containsSlice(Seq("-s", wire)))
      assertEquals(cli.spawnCalls.head.cwd, workDir)

  test("the next turn of the session resumes it"):
    val cli = new SpawnStubCliRunner(List(successful, successful))
    SupervisedBackend.using(backend(cli)): backend =>
      val _ = backend.runAutonomous("seed", sid, AgentConfig())
      val _ = backend.runAutonomous("continue", sid, AgentConfig())
      assert(
        cli.calls(1).containsSlice(Seq("--resume", wire))
      )

  private def assertResumesEarlierAttempt(grokHome: os.Path): Unit =
    SupervisedBackend.using(
      backend(new SpawnStubCliRunner(Nil), grokHome = grokHome)
    ): backend =>
      assertEquals(
        backend.sessions.dispatchFor(sid),
        Dispatch.Resume(sid.onWire, ResumeOrigin.EarlierAttempt)
      )

  test("a session grok's agent host holds resumes as an earlier attempt's"):
    val grokHome = TempDirs.dir()
    agentHostSessionOnDisk(grokHome)
    assertResumesEarlierAttempt(grokHome)

  test("a session grok holds under its working directory resumes too"):
    val grokHome = TempDirs.dir()
    os.makeDir.all(grokHome / "sessions" / "%2Frepo" / wire)
    assertResumesEarlierAttempt(grokHome)

  test("a rehydrated id grok no longer holds opens fresh"):
    SupervisedBackend.using(backend(new SpawnStubCliRunner(Nil))): backend =>
      backend.sessions.rehydrate(sid, sid.onWire)
      assertEquals(
        backend.sessions.dispatchFor(sid),
        Dispatch.Fresh(Some(sid.onWire))
      )

  test("a rehydrated id is fresh when grok holds only other sessions"):
    val grokHome = TempDirs.dir()
    val other = "6f0f1234-5678-4abc-9def-000000000002"
    os.write(
      grokHome / "agent-host" / "sessions" / other / "meta.json",
      "{}",
      createFolders = true
    )
    os.makeDir.all(grokHome / "sessions" / "%2Frepo" / other)
    SupervisedBackend.using(
      backend(new SpawnStubCliRunner(Nil), grokHome = grokHome)
    ): backend =>
      backend.sessions.rehydrate(sid, sid.onWire)
      assertEquals(
        backend.sessions.dispatchFor(sid),
        Dispatch.Fresh(Some(sid.onWire))
      )

  test("the system prompt is folded into -p's value"):
    val cli = new SpawnStubCliRunner(List(successful))
    SupervisedBackend.using(backend(cli)): backend =>
      val _ = backend.runAutonomous(
        "the request",
        sid,
        AgentConfig(systemPrompt = Some("the rules"), tools = ToolSet.ReadOnly)
      )
      val prompt = cli.calls.head(cli.calls.head.indexOf("-p") + 1)
      assert(prompt.contains("the rules"), prompt)
      assert(prompt.endsWith("the request"), prompt)

  test("grok declares RawText structured-output mode"):
    assertEquals(
      backend(new SpawnStubCliRunner(Nil)).structuredOutputMode,
      StructuredOutputMode.RawText
    )

  private val home = os.root / "home" / "u"
  private val cwd = os.root / "repo"

  private def grokHome(value: Option[String]): os.Path =
    val env = value.fold(Map.empty[String, String])(v => Map("GROK_HOME" -> v))
    GrokBackend.grokHome(env.get, home, cwd)

  test("an unset GROK_HOME is ~/.grok"):
    assertEquals(grokHome(None), home / ".grok")

  test("an empty GROK_HOME is ~/.grok"):
    assertEquals(grokHome(Some("")), home / ".grok")

  test("a relative GROK_HOME resolves against grok's working directory"):
    assertEquals(grokHome(Some("g")), cwd / "g")

  test("an absolute GROK_HOME is used as is"):
    assertEquals(grokHome(Some("/opt/grok")), os.root / "opt" / "grok")
