package orca.shell.create

import orca.effect.FileSystem
import orca.agents.BackendTag
import orca.backend.cursor.CursorWorkspaceTrust
import orca.shell.ui.ShellOutput
import orca.settings.{AgentSpec, SettingsFile, SettingsScope}
import orca.shell.{OrcaBuild, ShellEnv, Tier}
import orca.subprocess.Spawn
import orca.util.PromptResource

import scala.util.control.NonFatal

/** Creates a new flow by authoring it through the built-in `quick.sc` flow (ADR
  * 0021 §9): extracts the bundled API material, builds the initial prompt. The
  * menu wiring itself (target-tier/filename/goal prompts) lives in
  * `menu.AuthoringMenu`; the flow launch lives in
  * `orca.shell.actions.AuthorAction`.
  */
private[shell] object FlowAuthoring:

  private val resourcePrefix = "/orca/shell/api/"

  /** The bundled files' basenames, matching the resource-generator's output
    * (build.sbt) — the documentation pages joined into one file, plus the two
    * example flows used as few-shot material.
    */
  private val bundledNames =
    List("orca-docs.md", "implement.sc", "epics.sc")

  /** Ensures a `.sc` suffix on a user-supplied filename. */
  def normalizedFileName(raw: String): String =
    if raw.endsWith(".sc") then raw else s"$raw.sc"

  /** Words dropped from [[localFilenameSlug]]'s slug — common enough to appear
    * in almost any goal sentence without saying anything about the flow itself.
    */
  private val slugStopwords =
    Set("a", "an", "the", "to", "for", "and", "of", "in", "on", "with")

  private val slugWordCount = 4

  /** Proposes a `.sc` filename from a goal description, kebab-casing its first
    * few meaningful words: lowercase, split on runs of non-letter/non-digit
    * characters (unicode-aware, so accented input splits the same as plain
    * ASCII), drop [[slugStopwords]], keep the first [[slugWordCount]]
    * survivors, join with `-`. A goal that yields no words at all (empty,
    * punctuation-only, or entirely stopwords) falls back to `new-flow.sc`
    * rather than an empty name. This is the local, no-LLM fallback
    * [[suggestFilename]] degrades to when the cheap slug-suggestion harness
    * call is slow, absent, or unreachable; either way the result is offered to
    * the user as an editable default (`ui.input`'s existing default-hint path),
    * never written unconfirmed.
    */
  def localFilenameSlug(goal: String): String =
    val words = goal
      .toLowerCase(java.util.Locale.ROOT)
      .split("[^\\p{L}\\p{N}]+")
      .filter(_.nonEmpty)
      .filterNot(slugStopwords.contains)
      .take(slugWordCount)
    val base = if words.isEmpty then "new-flow" else words.mkString("-")
    s"$base.sc"

  /** Fork target's default filename: the source's basename minus `.sc`, plus
    * `-fork.sc` — offered the same editable way as [[localFilenameSlug]].
    */
  def forkFilenameDefault(sourceName: String): String =
    val base =
      if sourceName.endsWith(".sc") then sourceName.dropRight(3)
      else sourceName
    s"$base-fork.sc"

  /** Non-interactive, one-shot-and-exit invocation of `agent` for the cheap
    * slug-suggestion call ([[suggestFilename]]), verified against each
    * installed CLI's `--help`: claude's `-p`/`--print`, codex's `exec`
    * subcommand, gemini's `-p`/`--prompt`, opencode's `run` subcommand, and
    * pi's `-p`/`--print`. Claude always gets `--model haiku`, whatever its pin
    * — a slug needs the cheapest tier, and the user's default (often opus)
    * would double the latency. The other CLIs get the configured pin, if any,
    * since their cheap-model names are provider- or install-specific; a slow
    * pinned model only costs the local fallback.
    */
  def slugArgv(agent: AgentSpec, prompt: String): Seq[String] =
    val binary = agent.backend.cliBinary
    val pin = agent.model.toSeq.flatMap(m => Seq("--model", m))
    agent.backend match
      case BackendTag.ClaudeCode =>
        Seq(binary, "-p", "--model", "haiku", prompt)
      case BackendTag.Codex => Seq(binary, "exec") ++ pin :+ prompt
      case BackendTag.Pi    => Seq(binary, "-p") ++ pin :+ prompt
      // gemini's `-p` takes the prompt as its value.
      case BackendTag.Gemini => Seq(binary) ++ pin ++ Seq("-p", prompt)
      case BackendTag.Cursor =>
        Seq(binary, "-p", "--plan", "--output-format", "text") ++ pin :+ prompt
      case BackendTag.Opencode => Seq(binary, "run") ++ pin :+ prompt

  /** The cheap slug-suggestion prompt: asks for nothing but a bare filename, so
    * [[sanitizeSlug]] has the best chance of a clean answer to sanitize.
    */
  def slugPrompt(goal: String): String =
    // No `stripMargin` over `goal`: it is the user's typed text, whose
    // `|`-leading lines it would eat.
    s"""Suggest a short lowercase-kebab-case filename (letters, digits, and
       |hyphens only, no file extension, no explanation) for a script whose
       |goal is:""".stripMargin + "\n" + goal +
      "\n\nReply with ONLY the filename, nothing else."

  /** [[slugPrompt]]'s fork counterpart: the same bare-filename ask, grounded in
    * the source flow's name and one-line description plus the user's described
    * changes, so the suggestion names what the FORK does differently rather
    * than restating the source's own goal. `sourceDescription` is whatever the
    * caller already read off the source file (e.g. `DiscoveredFlow.description`
    * — [[orca.shell.flows.FlowDescription]]'s line-1 `//` convention), not
    * re-read here.
    */
  def forkSlugPrompt(
      sourceName: String,
      sourceDescription: Option[String],
      changes: String
  ): String =
    val description = sourceDescription.getOrElse("(no description)")
    // No `stripMargin` over `changes`: it is the user's typed text, whose
    // `|`-leading lines it would eat.
    s"""Suggest a short lowercase-kebab-case descriptor (1-3 words; letters,
       |digits, and hyphens only; no file extension, no explanation) for the
       |change a fork makes to an existing script. The descriptor will be
       |appended to the source script's filename.
       |
       |Source script: $sourceName
       |Source description: $description
       |
       |Changes made in the fork:""".stripMargin + "\n" + changes +
      "\n\nReply with ONLY the descriptor, nothing else."

  private val maxSlugLength = 50

  private def toKebab(text: String): String =
    text
      .toLowerCase(java.util.Locale.ROOT)
      .replaceAll("[^a-z0-9]+", "-")
      .replaceAll("-{2,}", "-")
      .stripPrefix("-")
      .stripSuffix("-")

  /** Sanitizes arbitrary text — a harness's raw slug reply, or anything else —
    * into a valid flow filename: lowercase kebab-case, letters/digits/hyphens
    * only, length-bounded, `.sc`-suffixed. Falls back to `new-flow.sc` when
    * nothing survives (an empty string, or one that's pure punctuation/
    * whitespace).
    */
  def sanitizeSlug(raw: String): String =
    val stripped = toKebab(raw.stripSuffix(".sc"))
    val bounded =
      if stripped.length > maxSlugLength then
        toKebab(stripped.take(maxSlugLength))
      else stripped
    if bounded.isEmpty then "new-flow.sc" else normalizedFileName(bounded)

  // A real `claude -p --model haiku` call measures ~11s cold; 4s guaranteed
  // the local fallback always won.
  private val slugTimeoutMillis = 20000L

  /** Shared engine behind [[suggestFilename]] and [[suggestFilenameForFork]]:
    * runs `agent` non-interactively on `prompt` (via [[slugArgv]]) with a short
    * timeout, sanitizes its last non-blank output line through
    * [[sanitizeSlug]], and falls back to `fallback` whenever the harness is
    * unreachable, too slow, exits non-zero, or replies with nothing
    * [[sanitizeSlug]] can turn into more than `new-flow.sc`. This is a nicety
    * layered on top of a fully-working local fallback, never something the
    * caller blocks on indefinitely. `runner` is injected for testing — a stub
    * returning canned stdout, or `None` to simulate an unreachable/timed-out
    * harness — and defaults to a real, timeout-bounded [[os.proc]] spawn
    * ([[runSlugProc]]).
    */
  private def runSlugSuggestion(
      agent: AgentSpec,
      prompt: String,
      fallback: => String,
      timeoutMillis: Long,
      runner: (Seq[String], Long) => Option[String]
  ): String =
    val lastLine =
      slugReply(runner(slugArgv(agent, prompt), timeoutMillis), os.pwd).toList
        .flatMap(_.linesIterator.map(_.trim))
        .filter(_.nonEmpty)
        .lastOption
    lastLine.map(sanitizeSlug) match
      case Some(slug) if slug != "new-flow.sc" => slug
      case _                                   => fallback

  /** Best-effort filename suggestion for a new flow — the "cheap slug prompt"
    * ([[runSlugSuggestion]]) over [[slugPrompt]], falling back to
    * [[localFilenameSlug]]'s local word-based derivation.
    */
  def suggestFilename(
      agent: AgentSpec,
      goal: String,
      timeoutMillis: Long = slugTimeoutMillis,
      runner: (Seq[String], Long) => Option[String] = runSlugProc
  ): String =
    runSlugSuggestion(
      agent,
      slugPrompt(goal),
      localFilenameSlug(goal),
      timeoutMillis,
      runner
    )

  /** The configured coding-role agent (harness + model pin) from the global
    * settings file, falling back to unpinned claude when the file is absent or
    * unparseable — the same fallback the wizard uses for an undetected default.
    * The cheap filename suggestion always runs on this agent, not a harness
    * choice.
    */
  def configuredCodingAgent(globalSettingsPath: os.Path): AgentSpec =
    Option
      .when(os.exists(globalSettingsPath))(os.read(globalSettingsPath))
      .flatMap(content =>
        SettingsFile.parse(content, SettingsScope.UserGlobal).toOption
      )
      .flatMap(_.agents.coding)
      .getOrElse(AgentSpec(BackendTag.ClaudeCode, None))

  /** The new flow's filename suggestion (the cheap slug prompt): runs the
    * configured coding agent — not the harness picked later in the same
    * create-flow attempt — non-interactively via [[suggestFilename]], falling
    * back to its own local word-based derivation within a few seconds if that
    * harness is slow, absent, or unreachable.
    */
  def suggestFilenameForGoal(goal: String)(using env: ShellEnv): String =
    suggestFilename(configuredCodingAgent(env.configHome.settings), goal)

  /** The fork target's filename: `<source-stem>-<descriptor>.sc`, where the
    * descriptor is the cheap harness call's answer to [[forkSlugPrompt]]. The
    * source's identity is guaranteed structurally — the composition always
    * starts from the source's own stem, so the reply can only ever shape the
    * suffix (a reply that repeats the stem is deduplicated). Same never-blocks
    * contract as [[suggestFilenameForGoal]]; an unusable or slow reply falls
    * back to [[forkFilenameDefault]]. `timeoutMillis`/`runner` are exposed so
    * tests can stub the harness call.
    */
  def suggestFilenameForFork(
      sourceName: String,
      sourceDescription: Option[String],
      changes: String,
      timeoutMillis: Long = slugTimeoutMillis,
      runner: (Seq[String], Long) => Option[String] = runSlugProc
  )(using env: ShellEnv): String =
    val stem = toKebab(sourceName.stripSuffix(".sc"))
    val reply = runner(
      slugArgv(
        configuredCodingAgent(env.configHome.settings),
        forkSlugPrompt(sourceName, sourceDescription, changes)
      ),
      timeoutMillis
    )
    val descriptor = slugReply(reply, env.workDir).toList
      .flatMap(_.linesIterator.map(_.trim))
      .filter(_.nonEmpty)
      .lastOption
      .map(reply => toKebab(reply.stripSuffix(".sc")))
      .map(_.stripPrefix(stem).stripPrefix("-"))
      .filter(d => d.nonEmpty && d != "fork")
    descriptor match
      case Some(d) => sanitizeSlug(s"$stem-$d")
      case None    => forkFilenameDefault(sourceName)

  /** Runs `argv` within `timeoutMillis`, returning its stdout on a zero exit. A
    * Cursor workspace-trust refusal returns both streams whatever the exit, so
    * [[slugReply]] can report it. `None` on a timeout (the process tree is
    * killed: os-lib's `destroy` recurses into `children()`), another non-zero
    * exit, or a failure to start. [[suggestFilename]]'s production runner.
    */
  private[shell] def runSlugProc(
      argv: Seq[String],
      timeoutMillis: Long
  ): Option[String] =
    try
      val proc =
        Spawn(argv, os.pwd, Map.empty, os.Pipe, os.Pipe, os.Pipe)
      try
        if !proc.waitFor(timeoutMillis) then None
        else
          val out = proc.stdout.text()
          val diagnostics = out + "\n" + proc.stderr.text()
          if argv.headOption.exists(arg =>
              os.Path(arg, os.pwd).last == BackendTag.Cursor.cliBinary
            ) && CursorWorkspaceTrust.required(diagnostics)
          then Some(diagnostics)
          else Option.when(proc.exitCode() == 0)(out)
      finally if proc.isAlive() then proc.destroy(shutdownGracePeriod = 0)
    catch case NonFatal(_) => None

  private def slugReply(
      output: Option[String],
      workDir: os.Path
  ): Option[String] =
    output.filter: text =>
      if CursorWorkspaceTrust.required(text) then
        ShellOutput.error(CursorWorkspaceTrust.guidance(workDir))
        false
      else true

  /** `fileName` (`.sc` suffix ensured) in `tier`'s flows directory, which is
    * created if absent. Refuses on a filename collision — the authored file is
    * written there later, so a pre-existing file is never intended to be
    * overwritten. A dangling symlink counts as a collision.
    */
  def prepareTarget(tier: Tier, fileName: String)(using
      ShellEnv,
      FileSystem
  ): Either[String, FlowDestination] =
    val flowPath = tier.ensureFlowsDir / normalizedFileName(fileName)
    if os.exists(flowPath, followLinks = false) then
      Left(s"$flowPath already exists — pick a different name")
    else Right(FlowDestination.of(tier, flowPath))

  /** [[prepareTarget]] with an auto-derived, collision-free filename (ADR 0021
    * §9): keeps `baseName` when the target is free, else appends `-2`, `-3`, …
    * before the `.sc` suffix. Authoring never asks for a filename, so a taken
    * name is uniquified rather than refused.
    */
  def prepareAutoTarget(tier: Tier, baseName: String)(using
      ShellEnv,
      FileSystem
  ): FlowDestination =
    val normalized = normalizedFileName(baseName)
    val stem = normalized.stripSuffix(".sc")
    LazyList
      .from(1)
      .map(n => if n == 1 then normalized else s"$stem-$n.sc")
      .flatMap(name => prepareTarget(tier, name).toOption)
      .head

  /** A flow filename is documented as a bare filename, not a path — rejects one
    * containing a path separator (`../escape.sc`, `sub/dir.sc`) with a clean
    * usage error up front, before it ever reaches [[prepareTarget]]'s path
    * arithmetic (which, for a name with enough `..`s, os-lib can reject by
    * throwing a raw `PathError` instead of returning one). Shared by the CLI's
    * `create`/`fork` and the interactive new-flow prompt — either must
    * re-prompt/re-report on an invalid name rather than crash or silently
    * escape the target directory.
    */
  def validateFileName(fileName: String): Either[String, Unit] =
    Either.cond(
      !fileName.contains("/") && !fileName.contains("\\"),
      (),
      s"'$fileName' isn't a valid flow filename — path separators aren't allowed"
    )

  /** [[prepareTarget]], with any exception os-lib's path arithmetic throws for
    * a filename that survived [[validateFileName]] but still drives it outside
    * the filesystem root (e.g. `os.PathError.AbsolutePathOutsideRoot` — every
    * `os.PathError` variant is a plain `IllegalArgumentException`, there's no
    * shared marker type to catch) converted to a clean `Left` instead of
    * propagating as an uncaught exception.
    */
  def safePrepareTarget(tier: Tier, fileName: String)(using
      ShellEnv,
      FileSystem
  ): Either[String, FlowDestination] =
    try prepareTarget(tier, fileName)
    catch
      case _: IllegalArgumentException =>
        Left(s"'$fileName' isn't a valid flow filename")

  /** Writes the bundled documentation + two example flows into
    * `<cacheBase>/orca-api-<version>/`, returning that directory. `cacheBase`
    * must be the cache of a freshly created authoring sandbox
    * ([[orca.shell.actions.AuthorAction]]), so the material sits inside the
    * workspace the coding agent runs in (ADR 0021 §9) and the directory does
    * not exist yet.
    */
  def extractApiMaterial(cacheBase: os.Path, version: String): os.Path =
    val dir = cacheBase / s"orca-api-$version"
    os.makeDir.all(dir)
    bundledNames.foreach: name =>
      os.write(dir / name, PromptResource.load(resourcePrefix + name))
    dir

  /** The exact `//> using` header lines a new flow file starts with: `build`'s
    * [[OrcaBuild.usingDirectives]] between the scala and jvm pins. Shared by
    * [[initialPrompt]] (states it as an instruction to the authoring agent) and
    * [[skeletonFlow]] (writes it verbatim), so a hand-written skeleton and an
    * agent-authored file pin the same way.
    */
  private def versionPinLines(build: OrcaBuild): String =
    s"""//> using scala ${OrcaBuild.scalaVersion}
       |${build.usingDirectives}
       |//> using jvm 21""".stripMargin

  /** The authoring task handed to the built-in `quick.sc` flow as its
    * `userPrompt` (ADR 0021 §9): the goal and target path, the verbatim
    * version-pinned header to start the file with, the line-1 `//` description
    * convention, pointers to the extracted docs/examples, the `scala-cli
    * compile` verification step, the runtime-vs-compile-time rules caveat, and
    * — last resort only — the docs' source tree at `build`'s git ref. Kept in
    * one place since the prompt text is itself the deliverable.
    */
  def initialPrompt(
      goal: String,
      targetPath: os.Path,
      apiDir: os.Path,
      build: OrcaBuild
  ): String =
    val docs = apiDir / "orca-docs.md"
    val example1 = apiDir / "implement.sc"
    val example2 = apiDir / "epics.sc"
    // The goal now comes from a multiline prompt (inputMultiline), so it's
    // indented as its own block rather than trailing "Goal: " on one line —
    // keeps a multi-paragraph goal visually distinct from the rest of the
    // prompt instead of running the first line on with the label.
    s"""Write a new Orca flow at $targetPath.
       |
       |Goal:""".stripMargin +
      "\n" + indentBlock(goal) + "\n\n" +
      s"""Start the file with this exact header (the pinned version matches the
         |orca build this flow was launched from):
         |${versionPinLines(build)}
         |
         |Line 1 of the file must be a `//` comment giving a one-line description
         |of the flow — the shell's flow listing uses it as the description.
         |
         |The Orca documentation is at $docs — read it before writing the
         |flow. Two example flows are at $example1 and $example2; start from
         |whichever is closer to the goal.
         |
         |After writing the file, verify it with `scala-cli compile $targetPath`
         |and fix errors until it compiles.
         |
         |Caveat: some authoring rules (fork-boundary captures, stage
         |push-after-commit ordering, no concurrent stages) are enforced at runtime,
         |not by the compiler — a script can compile and still violate them.
         |Follow the documentation's "Stages" page beyond what the compiler
         |catches.
         |
         |Last resort, only if the local documentation above is somehow missing:
         |its source is at
         |https://github.com/VirtusLab/orca/tree/${build.gitRef}/docs
         |""".stripMargin

  /** Two-space-indents every line of `text` — the shared block-quoting used by
    * [[initialPrompt]]'s goal and [[forkPrompt]]'s change description, both of
    * which come from `inputMultiline` and so may be several lines long. Callers
    * concatenate the result: interpolating it into a `stripMargin` block would
    * eat the leading `|` of a table or margin block the user typed.
    */
  private def indentBlock(text: String): String =
    text.linesIterator.map(line => s"  $line").mkString("\n")

  /** Copies the fork's source flow to `<apiDir>/fork-source/<sourceName>` and
    * returns the copy — the path the authoring prompt points the coding agent
    * at, since the source itself lives outside the sandbox the agent runs in.
    * The subdirectory keeps a source that shares a bundled example's name
    * (forking the built-in `implement.sc`) from replacing that example.
    */
  def copyForkSource(
      sourcePath: os.Path,
      sourceName: String,
      apiDir: os.Path
  ): os.Path =
    val copy = apiDir / "fork-source" / sourceName
    os.copy(sourcePath, copy, createFolders = true)
    copy

  /** The shared tail of the fork/edit authoring task — documentation pointers,
    * the compile-check step, the runtime-rules caveat, and the last-resort docs
    * URL — appended after `opening` states what to do and to which paths.
    * Shared by [[forkPrompt]] and [[editPrompt]] so the two prompts, which
    * differ only in how they describe the action (copy-then-change vs.
    * edit-in-place), can't drift on everything else.
    */
  private def changePrompt(
      opening: String,
      targetPath: os.Path,
      apiDir: os.Path,
      build: OrcaBuild
  ): String =
    val docs = apiDir / "orca-docs.md"
    val example1 = apiDir / "implement.sc"
    val example2 = apiDir / "epics.sc"
    // `opening` already carries the user's typed changes: interpolating it here
    // would run a second `stripMargin` pass over that text.
    opening + "\n\n" +
      s"""The Orca documentation is at $docs — read it if the changes need API
         |surface the source doesn't already use. Two example flows are at
         |$example1 and $example2.
         |
         |After writing the file, verify it with `scala-cli compile $targetPath`
         |and fix errors until it compiles.
         |
         |Caveat: some authoring rules (fork-boundary captures, stage
         |push-after-commit ordering, no concurrent stages) are enforced at runtime,
         |not by the compiler — a script can compile and still violate them.
         |Follow the documentation's "Stages" page beyond what the compiler
         |catches.
         |
         |Last resort, only if the local documentation above is somehow missing:
         |its source is at
         |https://github.com/VirtusLab/orca/tree/${build.gitRef}/docs
         |""".stripMargin

  /** The authoring task for a fork (ADR 0021 §9): states the source path and
    * the described changes as one indivisible step (create the target by
    * copying the source and applying the changes — not two separate
    * deliverables, since there's no planner here to split them and no reviewer
    * should treat the copy as its own reviewable unit). `sourcePath` is the
    * copy [[copyForkSource]] made. The rest — API pointers, compile-check,
    * caveat — is [[changePrompt]]'s shared tail.
    */
  def forkPrompt(
      changes: String,
      sourcePath: os.Path,
      targetPath: os.Path,
      apiDir: os.Path,
      build: OrcaBuild
  ): String =
    val opening =
      s"""Create the Orca flow at $targetPath by copying $sourcePath and
         |applying these changes:""".stripMargin +
        "\n" + indentBlock(changes) + "\n\n" +
        s"""Keep the copied file's existing version-pinned header (`//> using
           |scala`/`//> using dep`/`//> using jvm`) and its line-1 `//`
           |one-line-description convention — update the description line only if
           |the fork's behavior changes enough to make the original one wrong.""".stripMargin
    changePrompt(opening, targetPath, apiDir, build)

  /** The authoring task for edit-by-agent (ADR 0021 §6/§9 amendment):
    * `targetPath` is a sandbox copy of `sourcePath` (the flow's own real path)
    * that gets copied back OVER the original on success — worded as an edit,
    * not a fork, since the user picked "Edit a flow"; [[forkPrompt]]'s "create
    * by copying" framing would misdescribe what they asked for even though the
    * underlying mechanics (copy, then apply changes) are the same. The rest —
    * API pointers, compile-check, caveat — is [[changePrompt]]'s shared tail.
    */
  def editPrompt(
      changes: String,
      sourcePath: os.Path,
      targetPath: os.Path,
      apiDir: os.Path,
      build: OrcaBuild
  ): String =
    val opening =
      s"""Edit the Orca flow: apply these changes to $targetPath, which is a
         |copy of $sourcePath:""".stripMargin +
        "\n" + indentBlock(changes) + "\n\n" +
        s"""Keep the file's existing version-pinned header (`//> using
           |scala`/`//> using dep`/`//> using jvm`) and its line-1 `//`
           |one-line-description convention — update the description line only if
           |these changes make the original one wrong.""".stripMargin
    changePrompt(opening, targetPath, apiDir, build)

  /** A hand-authored flow's starting point (ADR 0021 §9 amendment,
    * Create+hand): [[versionPinLines]] under a placeholder line-1 description
    * (the [[initialPrompt]] convention the shell's flow listing reads), the
    * bare `import orca.{*, given}`, and a `flow(OrcaArgs(args)):` body with a
    * TODO comment plus `()` — the minimum that compiles (a comment alone is not
    * a statement, so the indented block needs a real expression too), left for
    * the user to fill in.
    */
  def skeletonFlow(build: OrcaBuild): String =
    s"""// TODO: describe what this flow does
       |${versionPinLines(build)}
       |
       |import orca.{*, given}
       |
       |flow(OrcaArgs(args)):
       |  // TODO: implement the flow
       |  ()
       |""".stripMargin
