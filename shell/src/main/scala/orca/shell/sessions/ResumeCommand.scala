package orca.shell.sessions

import orca.agents.BackendTag

/** Per-harness interactive resume argv (ADR 0021 §8's resume table). This is
  * harness-session REATTACH — exec'ing the harness CLI's own resume flag
  * against a recorded wire id so its conversation continues — distinct from a
  * flow's own crash/resume (stage replay from the progress log, ADR 0018
  * §2.4/§2.5): that resumes a RUN, this resumes a CHAT.
  */
private[shell] object ResumeCommand:

  /** The wire id to resume `s` by, or why it is not resumable as far as a
    * static (no-live-call) check can tell: a wireId-less session — one that
    * never committed a turn. `Right` doesn't mean "definitely resumable" —
    * gemini's row still needs [[build]]'s live index lookup, and pi's its
    * session-dir check.
    */
  def staticGate(s: RecordedSession): Either[String, String] =
    s.wireId.toRight(
      s"${s.backend.harnessName} session has no resumable id"
    )

  /** Left = not resumable: [[staticGate]]'s checks, plus whatever the caller's
    * live lookups report — gemini's `geminiIndex` (it resumes by index, not by
    * uuid, so the caller looks the wire id up in
    * [[orca.backend.gemini.GeminiSessionList]]) and pi's `piSessionDir` (its
    * transcripts live on disk;
    * [[orca.shell.actions.SessionAction.piSessionDir]] resolves the path or
    * says why it can't). Each lookup is a function invoked only by its own
    * harness's branch, with the already-validated wire id — a non-applicable
    * lookup is never called, so it can't be mistaken for a failed one.
    *
    * Binary names come from [[orca.agents.BackendTag.binary]]. Also rejects
    * what [[validWireId]] does.
    */
  def build(
      s: RecordedSession,
      geminiIndex: String => Option[Int],
      piSessionDir: String => Either[String, os.Path]
  ): Either[String, Seq[String]] =
    validWireId(s).flatMap: wireId =>
      val binary = s.backend.binary
      s.backend match
        case BackendTag.ClaudeCode =>
          Right(Seq(binary, "--resume", wireId))
        // A codex thread keeps the `never` approval policy orca's turns set;
        // without the override the TUI fails sandbox-blocked commands instead
        // of asking the user.
        case BackendTag.Codex =>
          Right(
            Seq(
              binary,
              "-c",
              "approval_policy=\"on-request\"",
              "resume",
              wireId
            )
          )
        case BackendTag.Opencode    => Right(Seq(binary, "--session", wireId))
        case BackendTag.Grok        => Right(Seq(binary, "--resume", wireId))
        case BackendTag.Antigravity =>
          Right(Seq(binary, "--conversation", wireId))
        case BackendTag.Gemini =>
          geminiIndex(wireId) match
            case Some(index) =>
              Right(Seq(binary, "--resume", index.toString))
            case None =>
              Left(
                s"no matching session found via `$binary --list-sessions`"
              )
        case BackendTag.Pi =>
          // An absolute --session-dir, so the argv doesn't depend on the
          // child's cwd matching the attempt's workDir.
          piSessionDir(wireId).map: dir =>
            Seq(binary, "--session-dir", dir.toString, "--continue")

  /** A best-effort command to run before [[build]]'s argv, or `None`. An
    * opencode session keeps the permission rules orca's last turn set on it
    * (normally cleared at turn end, but a killed run skips that), and they
    * would restrict the user's own prompts, so this clears them.
    */
  def preparation(s: RecordedSession): Option[Seq[String]] =
    s.backend match
      case BackendTag.Opencode =>
        validWireId(s).toOption.map: wireId =>
          Seq(
            s.backend.harnessName,
            "api",
            "PATCH",
            s"/api/session/$wireId",
            "--data",
            """{"permissions":[]}"""
          )
      case BackendTag.ClaudeCode | BackendTag.Codex | BackendTag.Gemini |
          BackendTag.Grok | BackendTag.Pi | BackendTag.Antigravity =>
        None

  /** Rejects a blank wireId or one starting with `-`: passed straight into an
    * argv slot, such a value could be parsed as a flag by the harness CLI.
    */
  private def validWireId(s: RecordedSession): Either[String, String] =
    staticGate(s).flatMap: wireId =>
      if wireId.isBlank || wireId.startsWith("-") then
        Left(s"recorded wireId `$wireId` is not a valid session id")
      else Right(wireId)
