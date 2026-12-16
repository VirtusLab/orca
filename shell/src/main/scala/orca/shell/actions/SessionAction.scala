package orca.shell.actions

import orca.effect.{FileSystem, Processes}
import org.jline.terminal.Terminal
import orca.shell.run.ChildTerminal
import orca.shell.sessions.{
  CursorHistoryFailure,
  ResumeCommand,
  SessionNaming,
  SessionSelection
}
import orca.shell.ui.ShellOutput
import orca.subprocess.{CliRunner, OsProcCliRunner, QuietProc, Spawn}
import orca.backend.gemini.GeminiSessionList
import orca.backend.pi.PiSessionStore
import orca.backend.cursor.{CursorBackend, CursorProfile, CursorSessionStore}

import java.time.Instant
import scala.util.Try
import scala.util.control.NonFatal

/** Resumes a recorded harness session (ADR 0021 §8): reattaches to a harness's
  * own conversation via its CLI resume flag ([[ResumeCommand]]). Not to be
  * confused with a flow's crash/resume (stage replay from the progress log, ADR
  * 0018 §2.4/§2.5) — that resumes a run, this resumes a chat. The picker that
  * produces `selection` lives in `ShellMenu.continueSession`.
  */
private[shell] object SessionAction:

  /** The resolved session's identity, printed immediately before [[resume]]
    * execs its harness child (security fold-in, ADR 0021 §10), by both the
    * CLI's tty-gated `orca continue` and the interactive picker. A no-selector
    * `orca continue` could otherwise resume whatever session a hostile repo's
    * `.orca/cache/runs/` event log names without the user ever having chosen
    * it; the notice gives them a chance to Ctrl-C.
    */
  def resumeNotice(selection: SessionSelection): String =
    identityNotice(
      selection,
      selection.session.backend.harnessName
    )

  /** The notice [[resumeNotice]] prints — name, harness, stage, recorded
    * branch, crashed status, and `workDir`. `harnessName` is the settings-file
    * harness name (`claude`, `codex`, …), not the recorded `backend` tag.
    */
  def identityNotice(selection: SessionSelection, harnessName: String): String =
    val session = selection.session
    val name = SessionNaming.displayName(session)
    val stage = session.stage.fold("")(s => s", stage '$s'")
    val branch =
      selection.attempt.branch.fold("")(b => s", on branch '${b.value}'")
    val crashed = SessionNaming.crashedSuffix(selection.observedStatus)
    s"resuming session '$name' [$harnessName]$stage$branch, in ${selection.attempt.workDir}$crashed"

  /** Parses the attempt's recorded `workDir` and confirms it's still a
    * directory — a checkout deleted after its run finished otherwise crashes
    * resume: `os.Path` throws `IllegalArgumentException` on a relative or
    * malformed string, and `os.proc`'s `cwd` throws `IOException` on a
    * well-formed but now-missing directory. Both collapse to the one message
    * here rather than propagating past the caller.
    */
  private[shell] def validatedWorkDir(raw: String): Either[String, os.Path] =
    val resolved =
      try Some(os.Path(raw)).filter(p => Try(os.isDir(p)).getOrElse(false))
      catch case NonFatal(_) => None
    resolved.toRight(s"the recorded working directory $raw no longer exists")

  /** Pi's transcript dir for the session's recorded `wireId` under its
    * `workDir`, or why the chat can't be reattached — the pi counterpart to the
    * gemini index lookup below. Applies [[PiSessionStore.resumable]], the same
    * predicate the backend's own probe uses. Each cause reads back separately,
    * since "pruned" and "the id isn't a directory name" call for different user
    * reactions.
    */
  private[shell] def piSessionDir(
      wireId: String,
      workDir: os.Path
  )(using FileSystem): Either[String, os.Path] =
    PiSessionStore
      .dirFor(workDir, wireId)
      .toRight(
        s"the recorded pi session id `${displayable(wireId)}` is not a directory name"
      )
      .flatMap: dir =>
        if PiSessionStore.resumable(dir, workDir, Instant.now()) then Right(dir)
        else
          Left(
            s"no resumable pi transcript at $dir — pruned by the session-cache " +
              "retention, cleaned with the checkout, recorded under a different " +
              "checkout path, or never written"
          )

  /** Whether Cursor's history for `wireId` in `workDir` verifies, through the
    * backend's own session probe, or why the chat can't be reattached.
    */
  private[shell] def cursorHistory(
      wireId: String,
      workDir: os.Path,
      cli: CliRunner = OsProcCliRunner,
      env: String => Option[String] = sys.env.get
  )(using FileSystem, Processes): Either[CursorHistoryFailure, Unit] =
    val chatsRoot = CursorProfile.chatsRoot(workDir, env, os.home)
    Either.cond(
      CursorBackend.historyProbe(cli, chatsRoot)(workDir, wireId),
      (),
      new CursorHistoryFailure(CursorSessionStore.missingHistory(workDir))
    )

  // The id just failed the safe-charset check, so it's arbitrary bytes from an
  // editable file — never interpolated into terminal output raw.
  private def displayable(raw: String): String =
    raw.filterNot(_.isControl).take(80)

  /** Hands [[ResumeCommand.build]] the harness lookups — gemini's index (its
    * [[GeminiSessionList]] from the attempt's `workDir`, matched against the
    * wire id), pi's [[piSessionDir]] and Cursor's local history check — each
    * invoked only by its own harness's branch, then execs the resume command as
    * a tty-inherited child under [[ChildTerminal.withChild]] (ADR 0021 §2) from
    * that same `workDir` — which may differ from the shell's own cwd
    * (claude/gemini/opencode scope session lookup by cwd; pi's transcripts live
    * under it). A failed or missing `gemini` binary is treated the same as
    * "index not found": [[ResumeCommand.build]] reports it as not resumable.
    * [[validatedWorkDir]] guards the attempt's `workDir` up front, and the
    * lookups run under it; the exec itself is further wrapped in a `NonFatal`
    * backstop (e.g. the checkout vanishing in the gap between that check and
    * this exec, or the resume binary itself being missing). Left carries the
    * final "can't resume"/"resume failed" message without ever spawning a
    * process on the former; Right carries the resumed child's exit code.
    */
  def resume(
      terminal: Terminal,
      selection: SessionSelection
  )(using FileSystem, Processes): Either[String, Int] =
    validatedWorkDir(selection.attempt.workDir) match
      case Left(reason)   => Left(s"can't resume — $reason")
      case Right(workDir) =>
        def geminiIndex(uuid: String): Option[Int] =
          try
            val listing = QuietProc.call(GeminiSessionList.argv, cwd = workDir)
            GeminiSessionList.indexOf(listing.out.text(), uuid)
          catch case NonFatal(_) => None
        ResumeCommand.build(
          selection.session,
          geminiIndex = geminiIndex,
          piSessionDir = piSessionDir(_, workDir),
          cursorHistory = cursorHistory(_, workDir)
        ) match
          case Left(reason) => Left(s"can't resume — ${reason.getMessage}")
          case Right(argv)  =>
            ResumeCommand
              .preparation(selection.session)
              .foreach: prep =>
                prepare(prep, workDir).left.foreach: reason =>
                  ShellOutput.info(
                    s"couldn't clear orca's tool limits on this session, so the agent may refuse tools — $reason"
                  )
            try
              val exitCode = ChildTerminal.withChild(terminal):
                Spawn.inheritingStdio(argv, workDir)
              ShellOutput.info(s"session ended (exit code $exitCode)")
              Right(exitCode)
            catch case NonFatal(e) => Left(s"resume failed — ${e.getMessage}")
