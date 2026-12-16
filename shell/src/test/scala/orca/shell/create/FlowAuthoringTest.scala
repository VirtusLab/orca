package orca.shell.create

import orca.testkit.Effects.given

import orca.agents.BackendTag
import orca.settings.AgentSpec
import orca.shell.{OrcaBuild, ShellEnv, TestShellEnv, Tier}
import orca.testkit.TempDirs

class FlowAuthoringTest extends munit.FunSuite:

  private given ShellEnv = TestShellEnv()

  private val resourcePrefix = "/orca/shell/api/"

  private val release = OrcaBuild.Release("0.0.18")

  /** The build's Scala version, independent of the resource the shell reads. */
  private val scalaPin: String =
    "//> using scala " + sys.props.getOrElse(
      "orca.build.scalaVersion",
      sys.error("-Dorca.build.scalaVersion unset — see build.sbt")
    )

  private def resourceText(name: String): String =
    val stream = getClass.getResourceAsStream(resourcePrefix + name)
    assert(stream != null, s"missing resource $name")
    try
      new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    finally stream.close()

  // --- extractApiMaterial ---

  test("extractApiMaterial writes the three bundled files, matching resources"):
    val target = TempDirs.dir()
    val dir = FlowAuthoring.extractApiMaterial(target, "0.0.18")
    assertEquals(dir, target / "orca-api-0.0.18")
    List("orca-docs.md", "implement.sc", "epics.sc").foreach: name =>
      assertEquals(os.read(dir / name), resourceText(name))

  // --- initialPrompt ---

  private val targetPath = os.root / "work" / ".orca" / "flows" / "new.sc"
  private val apiDir = os.root / "work" / ".orca" / "cache" / "orca-api-0.0.18"

  private def prompt: String =
    FlowAuthoring.initialPrompt(
      "sync issues nightly",
      targetPath,
      apiDir,
      release
    )

  test("initialPrompt states the goal and the target path"):
    assert(prompt.contains("sync issues nightly"))
    assert(prompt.contains(targetPath.toString))

  test("initialPrompt indents a multi-line goal as its own block"):
    val multilineGoal = "sync issues nightly\nand also close stale ones"
    val text = FlowAuthoring.initialPrompt(
      multilineGoal,
      targetPath,
      apiDir,
      release
    )
    assert(text.contains("  sync issues nightly"))
    assert(text.contains("  and also close stale ones"))

  test("initialPrompt keeps a goal line that starts with `|`"):
    val text = FlowAuthoring.initialPrompt(
      "compare the modes:\n| mode | effect |",
      targetPath,
      apiDir,
      release
    )
    assert(text.contains("\n  | mode | effect |"), text)

  test("initialPrompt states the verbatim version-pinned header"):
    assert(prompt.contains(scalaPin))
    assert(prompt.contains("""//> using dep "org.virtuslab::orca:0.0.18""""))
    assert(prompt.contains("//> using jvm 21"))

  test("initialPrompt points at the extracted docs and both examples"):
    assert(prompt.contains((apiDir / "orca-docs.md").toString))
    assert(prompt.contains((apiDir / "implement.sc").toString))
    assert(prompt.contains((apiDir / "epics.sc").toString))

  test("initialPrompt states the compile-check line"):
    assert(prompt.contains(s"scala-cli compile $targetPath"))

  test("initialPrompt states the runtime-vs-compile-time rules caveat"):
    assert(prompt.contains("enforced at runtime"))

  test("initialPrompt (release) has no ivy2Local repository line"):
    assert(!prompt.contains("ivy2Local"))

  test(
    "initialPrompt (snapshot) injects ivy2Local right after the dep pin, so the compile hint stays honest"
  ):
    val devPrompt =
      FlowAuthoring.initialPrompt(
        "sync issues nightly",
        targetPath,
        apiDir,
        OrcaBuild.Snapshot("0.0.18+5-abc")
      )
    val depLineIdx = devPrompt.linesIterator.indexWhere(
      _.contains("""//> using dep "org.virtuslab::orca:0.0.18+5-abc"""")
    )
    assert(depLineIdx >= 0, "expected a using-dep line")
    assertEquals(
      devPrompt.linesIterator.toList(depLineIdx + 1),
      "//> using repository ivy2Local"
    )

  test("initialPrompt's last-resort line is the tag-pinned docs source URL"):
    assert(
      prompt.contains(
        "https://github.com/VirtusLab/orca/tree/v0.0.18/docs"
      )
    )

  // --- localFilenameSlug ---

  test(
    "localFilenameSlug slugs the first four meaningful words, dropping stopwords"
  ):
    assertEquals(
      FlowAuthoring.localFilenameSlug(
        "Implement a rate limiter for the login endpoint"
      ),
      "implement-rate-limiter-login.sc"
    )

  test("localFilenameSlug lowercases and strips punctuation"):
    assertEquals(
      FlowAuthoring.localFilenameSlug("Fix the bug: NPE on save!!!"),
      "fix-bug-npe-save.sc"
    )

  test("localFilenameSlug handles unicode letters as ordinary word characters"):
    assertEquals(
      FlowAuthoring.localFilenameSlug("Résumé café münchen naïve"),
      "résumé-café-münchen-naïve.sc"
    )

  test(
    "localFilenameSlug falls back to new-flow.sc when nothing survives filtering (all stopwords)"
  ):
    assertEquals(
      FlowAuthoring.localFilenameSlug("the a to for and"),
      "new-flow.sc"
    )

  test("localFilenameSlug falls back to new-flow.sc on punctuation-only input"):
    assertEquals(FlowAuthoring.localFilenameSlug("!!! ??? ..."), "new-flow.sc")

  test("localFilenameSlug takes only the first four words, ignoring the rest"):
    assertEquals(
      FlowAuthoring.localFilenameSlug("one two three four five six seven"),
      "one-two-three-four.sc"
    )

  // --- slugArgv ---

  private def unpinned(tag: BackendTag): AgentSpec = AgentSpec(tag, None)

  test("slugArgv: claude uses -p with the cheap haiku model"):
    assertEquals(
      FlowAuthoring.slugArgv(unpinned(BackendTag.ClaudeCode), "suggest a name"),
      Seq("claude", "-p", "--model", "haiku", "suggest a name")
    )

  test("slugArgv: codex uses the exec subcommand"):
    assertEquals(
      FlowAuthoring.slugArgv(unpinned(BackendTag.Codex), "suggest a name"),
      Seq("codex", "exec", "suggest a name")
    )

  test("slugArgv: pi uses -p/--print"):
    assertEquals(
      FlowAuthoring.slugArgv(unpinned(BackendTag.Pi), "suggest a name"),
      Seq("pi", "-p", "suggest a name")
    )

  test("slugArgv: gemini uses -p/--prompt (the non-interactive/headless flag)"):
    assertEquals(
      FlowAuthoring.slugArgv(unpinned(BackendTag.Gemini), "suggest a name"),
      Seq("gemini", "-p", "suggest a name")
    )

  test("slugArgv: claude ignores the model pin for the cheap haiku model"):
    assertEquals(
      FlowAuthoring.slugArgv(
        AgentSpec(BackendTag.ClaudeCode, Some("opus")),
        "suggest a name"
      ),
      Seq("claude", "-p", "--model", "haiku", "suggest a name")
    )

  test("slugArgv: a non-claude harness gets the configured model pin"):
    assertEquals(
      FlowAuthoring.slugArgv(
        AgentSpec(BackendTag.Opencode, Some("anthropic/claude-haiku-4-5")),
        "suggest a name"
      ),
      Seq(
        "opencode",
        "run",
        "--model",
        "anthropic/claude-haiku-4-5",
        "suggest a name"
      )
    )

  test(
    "slugArgv: gemini's model pin goes before -p, whose value is the prompt"
  ):
    assertEquals(
      FlowAuthoring.slugArgv(
        AgentSpec(BackendTag.Gemini, Some("gemini-2.5-flash")),
        "suggest a name"
      ),
      Seq("gemini", "--model", "gemini-2.5-flash", "-p", "suggest a name")
    )

  test("slugArgv: opencode uses the run subcommand"):
    assertEquals(
      FlowAuthoring.slugArgv(unpinned(BackendTag.Opencode), "suggest a name"),
      Seq("opencode", "run", "suggest a name")
    )

  // --- slugPrompt ---

  test("slugPrompt states the goal and asks for only the filename"):
    val text = FlowAuthoring.slugPrompt("sync issues nightly")
    assert(text.contains("sync issues nightly"))
    assert(text.contains("Reply with ONLY the filename"))

  test("slugPrompt keeps a goal line that starts with `|`"):
    val text = FlowAuthoring.slugPrompt("compare:\n| mode | effect |")
    assert(text.contains("\n| mode | effect |"), text)

  // --- sanitizeSlug ---

  test("sanitizeSlug kebab-cases junk (mixed case, punctuation, spaces)"):
    assertEquals(
      FlowAuthoring.sanitizeSlug("Sure! Here's one: My Cool Flow"),
      "sure-here-s-one-my-cool-flow.sc"
    )

  test("sanitizeSlug strips an existing .sc suffix before re-appending it"):
    assertEquals(
      FlowAuthoring.sanitizeSlug("my-cool-flow.sc"),
      "my-cool-flow.sc"
    )

  test("sanitizeSlug falls back to new-flow.sc on punctuation/whitespace only"):
    assertEquals(FlowAuthoring.sanitizeSlug("   !!! ... ???  "), "new-flow.sc")

  test("sanitizeSlug bounds an unreasonably long reply"):
    val long = ("word" * 30)
    val result = FlowAuthoring.sanitizeSlug(long)
    assert(result.stripSuffix(".sc").length <= 50, result)

  // --- suggestFilename ---

  test("suggestFilename sanitizes the harness's last non-blank output line"):
    val runner: (Seq[String], Long) => Option[String] =
      (_, _) => Some("Thinking...\n\nSure, how about: My Cool Flow\n")
    val result =
      FlowAuthoring.suggestFilename(
        unpinned(BackendTag.ClaudeCode),
        "sync issues nightly",
        runner = runner
      )
    assertEquals(result, "sure-how-about-my-cool-flow.sc")

  test(
    "suggestFilename falls back to localFilenameSlug when the harness is unreachable/times out"
  ):
    val runner: (Seq[String], Long) => Option[String] = (_, _) => None
    val goal = "Implement a rate limiter for the login endpoint"
    assertEquals(
      FlowAuthoring
        .suggestFilename(
          unpinned(BackendTag.ClaudeCode),
          goal,
          runner = runner
        ),
      FlowAuthoring.localFilenameSlug(goal)
    )

  test(
    "suggestFilename falls back to localFilenameSlug when the harness reply sanitizes to nothing"
  ):
    val runner: (Seq[String], Long) => Option[String] =
      (_, _) => Some("   !!! ... ???  ")
    val goal = "Implement a rate limiter for the login endpoint"
    assertEquals(
      FlowAuthoring
        .suggestFilename(
          unpinned(BackendTag.ClaudeCode),
          goal,
          runner = runner
        ),
      FlowAuthoring.localFilenameSlug(goal)
    )

  test("suggestFilename passes slugArgv/slugPrompt through to the runner"):
    var seenArgv: Seq[String] = Nil
    val runner: (Seq[String], Long) => Option[String] =
      (argv, _) => { seenArgv = argv; Some("my-flow") }
    val _ = FlowAuthoring.suggestFilename(
      unpinned(BackendTag.Gemini),
      "sync issues nightly",
      runner = runner
    )
    assertEquals(
      seenArgv,
      FlowAuthoring.slugArgv(
        unpinned(BackendTag.Gemini),
        FlowAuthoring.slugPrompt("sync issues nightly")
      )
    )

  // --- forkSlugPrompt ---

  test(
    "forkSlugPrompt states the source name, description, and changes, and asks for the descriptor only"
  ):
    val text = FlowAuthoring.forkSlugPrompt(
      "implement-interactive.sc",
      Some("Implements a task interactively, pausing for user review"),
      "review the plan"
    )
    assert(text.contains("implement-interactive.sc"))
    assert(
      text.contains("Implements a task interactively, pausing for user review")
    )
    assert(text.contains("review the plan"))
    assert(text.contains("Reply with ONLY the descriptor"))

  test(
    "forkSlugPrompt states a placeholder when the source has no description"
  ):
    val text = FlowAuthoring.forkSlugPrompt("implement.sc", None, "add logging")
    assert(text.contains("(no description)"))

  test("forkSlugPrompt keeps a changes line that starts with `|`"):
    val text =
      FlowAuthoring.forkSlugPrompt("implement.sc", None, "cover:\n| a | b |")
    assert(text.contains("\n| a | b |"), text)

  // --- suggestFilenameForFork ---

  test(
    "suggestFilenameForFork composes <source-stem>-<descriptor>.sc from the reply"
  ):
    val runner: (Seq[String], Long) => Option[String] =
      (_, _) => Some("plan-review\n")
    val result = FlowAuthoring.suggestFilenameForFork(
      "implement-interactive.sc",
      Some("Implements a task interactively"),
      "review the plan",
      runner = runner
    )
    assertEquals(result, "implement-interactive-plan-review.sc")

  test(
    "suggestFilenameForFork keeps the source stem even when the reply repeats it"
  ):
    val runner: (Seq[String], Long) => Option[String] =
      (_, _) => Some("implement-interactive-plan-review")
    val result = FlowAuthoring.suggestFilenameForFork(
      "implement-interactive.sc",
      None,
      "review the plan",
      runner = runner
    )
    assertEquals(result, "implement-interactive-plan-review.sc")

  test(
    "suggestFilenameForFork falls back when the reply is just 'fork'"
  ):
    val runner: (Seq[String], Long) => Option[String] = (_, _) => Some("fork")
    val result = FlowAuthoring.suggestFilenameForFork(
      "implement-interactive.sc",
      None,
      "review the plan",
      runner = runner
    )
    assertEquals(
      result,
      FlowAuthoring.forkFilenameDefault("implement-interactive.sc")
    )

  test(
    "suggestFilenameForFork falls back to forkFilenameDefault when the harness is unreachable/times out"
  ):
    val runner: (Seq[String], Long) => Option[String] = (_, _) => None
    val result = FlowAuthoring.suggestFilenameForFork(
      "implement-interactive.sc",
      Some("Implements a task interactively"),
      "review the plan",
      runner = runner
    )
    assertEquals(
      result,
      FlowAuthoring.forkFilenameDefault("implement-interactive.sc")
    )

  test(
    "suggestFilenameForFork falls back to forkFilenameDefault when the harness reply sanitizes to nothing"
  ):
    val runner: (Seq[String], Long) => Option[String] =
      (_, _) => Some("   !!! ... ???  ")
    val result = FlowAuthoring.suggestFilenameForFork(
      "implement-interactive.sc",
      None,
      "review the plan",
      runner = runner
    )
    assertEquals(
      result,
      FlowAuthoring.forkFilenameDefault("implement-interactive.sc")
    )

  test(
    "suggestFilenameForFork passes forkSlugPrompt's text through to the runner"
  ):
    var seenPrompt: String = ""
    val runner: (Seq[String], Long) => Option[String] =
      (argv, _) => { seenPrompt = argv.last; Some("my-fork") }
    val _ = FlowAuthoring.suggestFilenameForFork(
      "implement-interactive.sc",
      Some("desc"),
      "review the plan",
      runner = runner
    )
    assertEquals(
      seenPrompt,
      FlowAuthoring.forkSlugPrompt(
        "implement-interactive.sc",
        Some("desc"),
        "review the plan"
      )
    )

  // --- forkFilenameDefault ---

  test("forkFilenameDefault strips .sc and appends -fork.sc"):
    assertEquals(
      FlowAuthoring.forkFilenameDefault("implement.sc"),
      "implement-fork.sc"
    )

  test("forkFilenameDefault appends -fork.sc even without a .sc source name"):
    assertEquals(
      FlowAuthoring.forkFilenameDefault("implement"),
      "implement-fork.sc"
    )

  // --- copyForkSource ---

  test("copyForkSource copies the source into apiDir's fork-source subdir"):
    val source = TempDirs.dir() / "implement.sc"
    os.write(source, "// a flow\n")
    val apiDir = TempDirs.dir()
    val resolved = FlowAuthoring.copyForkSource(source, "implement.sc", apiDir)
    assertEquals(resolved, apiDir / "fork-source" / "implement.sc")
    assertEquals(os.read(resolved), "// a flow\n")

  // --- forkPrompt ---

  private def fork: String =
    FlowAuthoring.forkPrompt(
      "add a rate limit",
      targetPath / os.up / "implement.sc",
      targetPath,
      apiDir,
      release
    )

  test("forkPrompt states the source path, the changes, and the target path"):
    assert(fork.contains("add a rate limit"))
    assert(fork.contains(targetPath.toString))
    assert(fork.contains((targetPath / os.up / "implement.sc").toString))

  test(
    "forkPrompt instructs creating the target by copying the source and applying changes"
  ):
    assert(fork.contains("Create the Orca flow"))
    assert(fork.contains("by copying"))

  test("forkPrompt points at the extracted docs and both examples"):
    assert(fork.contains((apiDir / "orca-docs.md").toString))
    assert(fork.contains((apiDir / "implement.sc").toString))
    assert(fork.contains((apiDir / "epics.sc").toString))

  test("forkPrompt states the compile-check line"):
    assert(fork.contains(s"scala-cli compile $targetPath"))

  test("forkPrompt states the runtime-vs-compile-time rules caveat"):
    assert(fork.contains("enforced at runtime"))

  test("forkPrompt indents a multi-line change description as its own block"):
    val multilineChanges = "add a rate limit\nand log rejected requests"
    val text = FlowAuthoring.forkPrompt(
      multilineChanges,
      targetPath / os.up / "implement.sc",
      targetPath,
      apiDir,
      release
    )
    assert(text.contains("  add a rate limit"))
    assert(text.contains("  and log rejected requests"))

  test("forkPrompt keeps a changes line that starts with `|`"):
    val text = FlowAuthoring.forkPrompt(
      "reword the header to:\n  |//> using jvm 21",
      targetPath / os.up / "implement.sc",
      targetPath,
      apiDir,
      release
    )
    assert(text.contains("\n    |//> using jvm 21"), text)

  // --- editPrompt (edit-by-agent's task — same tail as forkPrompt, distinct
  // opening: worded as an edit, since that's the action the user picked) ---

  private def edit: String =
    FlowAuthoring.editPrompt(
      "add a rate limit",
      targetPath / os.up / "implement.sc",
      targetPath,
      apiDir,
      release
    )

  test("editPrompt states the source path, the changes, and the target path"):
    assert(edit.contains("add a rate limit"))
    assert(edit.contains(targetPath.toString))
    assert(edit.contains((targetPath / os.up / "implement.sc").toString))

  test(
    "editPrompt is worded as an edit, not a fork — no 'Create'/'by copying'"
  ):
    assert(edit.contains("Edit the Orca flow"))
    assert(!edit.contains("Create the Orca flow"))
    assert(!edit.contains("by copying"))

  test("editPrompt points at the extracted docs and both examples"):
    assert(edit.contains((apiDir / "orca-docs.md").toString))
    assert(edit.contains((apiDir / "implement.sc").toString))
    assert(edit.contains((apiDir / "epics.sc").toString))

  test("editPrompt states the compile-check line"):
    assert(edit.contains(s"scala-cli compile $targetPath"))

  test("editPrompt states the runtime-vs-compile-time rules caveat"):
    assert(edit.contains("enforced at runtime"))

  test("editPrompt indents a multi-line change description as its own block"):
    val multilineChanges = "add a rate limit\nand log rejected requests"
    val text = FlowAuthoring.editPrompt(
      multilineChanges,
      targetPath / os.up / "implement.sc",
      targetPath,
      apiDir,
      release
    )
    assert(text.contains("  add a rate limit"))
    assert(text.contains("  and log rejected requests"))

  test("editPrompt keeps a changes line that starts with `|`"):
    val text = FlowAuthoring.editPrompt(
      "cover these cases:\n| input | expected |",
      targetPath / os.up / "implement.sc",
      targetPath,
      apiDir,
      release
    )
    assert(text.contains("\n  | input | expected |"), text)

  test("no wizard prompt leaks a `|` margin gutter from its static text"):
    // Each prompt now assembles from several literals, so a misplaced
    // `.stripMargin` would ship the markers to the authoring agent. None of
    // these fixtures' inputs contain a `|`, so any `|`-leading line is a leak.
    List(
      prompt,
      fork,
      edit,
      FlowAuthoring.slugPrompt("sync issues nightly"),
      FlowAuthoring.forkSlugPrompt("implement.sc", None, "add logging")
    ).foreach: text =>
      assert(!text.linesIterator.exists(_.trim.startsWith("|")), text)

  // --- prepareTarget / prepareAutoTarget ---

  test("prepareAutoTarget: a free name is used as-is"):
    val dir = TempDirs.dir()
    val target = FlowAuthoring.prepareAutoTarget(Tier.Project, "my-flow")(using
      TestShellEnv(dir)
    )
    assertEquals(target.flowPath, dir / ".orca" / "flows" / "my-flow.sc")

  test("prepareAutoTarget: a taken name is uniquified with -2, -3, …"):
    val dir = TempDirs.dir()
    os.write(dir / ".orca" / "flows" / "my-flow.sc", "", createFolders = true)
    os.write(dir / ".orca" / "flows" / "my-flow-2.sc", "")
    val target =
      FlowAuthoring.prepareAutoTarget(Tier.Project, "my-flow.sc")(using
        TestShellEnv(dir)
      )
    assertEquals(target.flowPath, dir / ".orca" / "flows" / "my-flow-3.sc")

  test("normalizedFileName adds a .sc suffix when missing"):
    assertEquals(FlowAuthoring.normalizedFileName("my-flow"), "my-flow.sc")

  test("normalizedFileName leaves an existing .sc suffix alone"):
    assertEquals(FlowAuthoring.normalizedFileName("my-flow.sc"), "my-flow.sc")

  test("prepareTarget (Project) ensures .orca/flows/ via OrcaDir.ensureFlows"):
    val workDir = TempDirs.dir()
    val result = FlowAuthoring.prepareTarget(Tier.Project, "my-flow")(using
      TestShellEnv(workDir)
    )
    assertEquals(
      result,
      Right(
        FlowDestination.Project(
          workDir / ".orca" / "flows" / "my-flow.sc",
          workDir
        )
      )
    )
    assert(os.isDir(workDir / ".orca" / "flows"))

  test("prepareTarget (Global) ensures the global flows dir exists"):
    given env: ShellEnv = TestShellEnv()
    val result = FlowAuthoring.prepareTarget(Tier.Global, "my-flow")
    assertEquals(
      result,
      Right(FlowDestination.Global(env.configHome.flows / "my-flow.sc"))
    )
    assert(os.isDir(env.configHome.flows))

  test("prepareTarget refuses a filename collision"):
    val workDir = TempDirs.dir()
    os.write(
      workDir / ".orca" / "flows" / "my-flow.sc",
      "// existing\n",
      createFolders = true
    )
    val result = FlowAuthoring.prepareTarget(Tier.Project, "my-flow")(using
      TestShellEnv(workDir)
    )
    result match
      case Left(message) => assert(message.contains("already exists"))
      case Right(path)   =>
        fail(s"expected a collision refusal, got Right($path)")

  // --- create/fork filename guard: no path separators (security review) ---

  test(
    "validateFileName: a name containing '..' plus '/' is rejected outright"
  ):
    assertEquals(
      FlowAuthoring.validateFileName("../escape.sc"),
      Left(
        "'../escape.sc' isn't a valid flow filename — path separators aren't allowed"
      )
    )

  test("validateFileName: a nested-directory name is rejected too"):
    assert(FlowAuthoring.validateFileName("sub/dir.sc").isLeft)

  test("validateFileName: a bare filename is accepted"):
    assertEquals(FlowAuthoring.validateFileName("my-flow.sc"), Right(()))

  test("safePrepareTarget: an ordinary name resolves like prepareTarget"):
    val dir = TempDirs.dir()
    val result =
      FlowAuthoring.safePrepareTarget(Tier.Project, "x.sc")(using
        TestShellEnv(dir)
      )
    assertEquals(
      result.map(_.flowPath),
      Right(dir / ".orca" / "flows" / "x.sc")
    )

  // --- skeletonFlow ---

  test("skeletonFlow states the same version pins as initialPrompt"):
    val skeleton = FlowAuthoring.skeletonFlow(release)
    assert(skeleton.contains(scalaPin))
    assert(skeleton.contains("""//> using dep "org.virtuslab::orca:0.0.18""""))
    assert(skeleton.contains("//> using jvm 21"))

  test("skeletonFlow (snapshot) injects ivy2Local, matching initialPrompt"):
    assert(
      FlowAuthoring
        .skeletonFlow(OrcaBuild.Snapshot("0.0.18+5-abc"))
        .contains("ivy2Local")
    )

  test("skeletonFlow (release) has no ivy2Local repository line"):
    assert(!FlowAuthoring.skeletonFlow(release).contains("ivy2Local"))

  test("skeletonFlow's line 1 is the description placeholder"):
    val lines = FlowAuthoring.skeletonFlow(release).linesIterator.toList
    assertEquals(lines.head, "// TODO: describe what this flow does")

  test(
    "skeletonFlow imports the API and has a flow(...) body with a TODO"
  ):
    val skeleton = FlowAuthoring.skeletonFlow(release)
    assert(skeleton.contains("import orca.{*, given}"))
    assert(skeleton.contains("flow(OrcaArgs(args)):"))
    assert(skeleton.contains("// TODO: implement the flow"))

  test(
    "skeletonFlow's flow(...) body has a real statement, not just a comment — a comment-only indented block is a Scala 3 syntax error"
  ):
    val skeleton = FlowAuthoring.skeletonFlow(release)
    val bodyLines = skeleton.linesIterator
      .dropWhile(!_.contains("flow(OrcaArgs(args)):"))
      .drop(1)
      .takeWhile(_.trim.nonEmpty)
      .toList
    assert(
      bodyLines.exists(line => !line.trim.startsWith("//")),
      s"expected a non-comment statement in the flow body, got: $bodyLines"
    )

  test(
    "Cursor naming keeps plan mode and surfaces stderr trust refusal before fallback"
  ):
    val dir = TempDirs.dir()
    val binary = dir / "cursor-agent"
    os.write(binary, "#!/bin/sh\necho 'Workspace Trust Required' >&2\nexit 1\n")
    os.perms.set(binary, "rwx------")
    val output = new java.io.ByteArrayOutputStream()
    val name = Console.withOut(output):
      FlowAuthoring.suggestFilename(
        AgentSpec(BackendTag.Cursor, None),
        "sync issues nightly",
        runner = (args, timeout) =>
          assert(args.contains("--plan"))
          FlowAuthoring.runSlugProc(binary.toString +: args.tail, timeout)
      )
    assertEquals(name, "sync-issues-nightly.sc")
    val notice = output.toString(java.nio.charset.StandardCharsets.UTF_8)
    assert(notice.contains(os.pwd.toString), notice)
    assert(notice.contains("interactively trust this exact checkout"), notice)
    assert(notice.contains("rerun Orca"), notice)

  test("fork naming surfaces trust refusal and retains the local fallback"):
    val output = new java.io.ByteArrayOutputStream()
    val name = Console.withOut(output):
      FlowAuthoring.suggestFilenameForFork(
        sourceName = "implement.sc",
        sourceDescription = None,
        changes = "add checks",
        runner = (_, _) => Some("Workspace Trust Required")
      )
    assertEquals(name, "implement-fork.sc")
    assert(
      output
        .toString(java.nio.charset.StandardCharsets.UTF_8)
        .contains(summon[ShellEnv].workDir.toString)
    )
