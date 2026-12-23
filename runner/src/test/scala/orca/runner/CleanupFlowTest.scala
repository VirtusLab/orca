package orca.runner

import orca.{OrcaDir, ReportedFailure, StackSettings}
import orca.testkit.{GitRepo, TempDirs}

import java.util.concurrent.atomic.AtomicReference

/** The settings file's `cleanup` commands, end to end through `runFlow`. */
class CleanupFlowTest extends munit.FunSuite:

  test("cleanup runs in the run's directory, after the body"):
    val workDir = GitRepo.seeded()
    val log = TempDirs.dir() / "log"
    writeSettings(workDir, s"cleanup = pwd >> $log\n")
    drive(workDir)(os.write(log, "body\n"))
    assertEquals(os.read.lines(log).toList, List("body", workDir.toString))

  test("cleanup runs when the body fails"):
    val workDir = GitRepo.seeded()
    val marker = TempDirs.dir() / "marker"
    writeSettings(workDir, s"cleanup = touch $marker\n")
    val _ = intercept[ReportedFailure]:
      drive(workDir)(throw new RuntimeException("boom"))
    assert(os.exists(marker))

  test("cleanup runs when setup fails"):
    val workDir = GitRepo.seeded()
    val marker = TempDirs.dir() / "marker"
    writeSettings(workDir, s"cleanup = touch $marker\n")
    // No stack key, so setup asks the stub agent to discover one; it throws.
    val _ = intercept[ReportedFailure]:
      drive(workDir, stackSettings = None)(())
    assert(os.exists(marker))

  test("a failing cleanup command is announced and the next one still runs"):
    val workDir = GitRepo.seeded()
    writeSettings(workDir, "cleanup = echo oops; exit 3\ncleanup = true\n")
    val steps = new AtomicReference[List[String]](Nil)
    drive(workDir, steps = steps)(())
    assertEquals(
      steps.get().filter(_.contains("cleanup:")),
      List(
        "warning: cleanup: `echo oops; exit 3` exited 3: oops",
        "cleanup: ran `true`"
      )
    )

  private def writeSettings(workDir: os.Path, content: String): Unit =
    os.write(OrcaDir.settingsPath(workDir), content, createFolders = true)

  private def drive(
      workDir: os.Path,
      stackSettings: Option[StackSettings] = Some(StackSettings.empty),
      steps: AtomicReference[List[String]] = new AtomicReference(Nil)
  )(body: orca.FlowBody): Unit =
    FlowHarness.driveFlow(
      workDir,
      wiring = FlowWiring(claude = Some(_ => StubAgent.claude)),
      stackSettings = stackSettings,
      listeners = List(FlowHarness.recordSteps(steps))
    )(body)
