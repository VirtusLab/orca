package orca.progress

import orca.{OrcaDir, RunKey, WorkspaceWrite}
import orca.effect.FileSystem
import orca.json.JsonFile

/** Persistent store for a single flow run's [[ProgressLog]]. One
  * implementation, [[ProgressStore.default]]; the trait lets tests inject a
  * failing store.
  *
  * Mutations are gated on [[WorkspaceWrite]] to mark them as index-like,
  * fork-opaque writes (ADR 0018 §6); a write off the token's thread throws.
  */
trait ProgressStore:
  /** The on-disk path of this store's JSON file. The stage commit force-adds
    * this single path so the log is committed even when `.orca/` is gitignored.
    */
  def path: os.Path

  /** Lenient load for the runtime's frequent reads: every non-`Loaded` outcome
    * collapses to `None`. Use [[loadDetailed]] where the difference matters.
    */
  def load()(using FileSystem): Option[ProgressLog]

  /** Classifies the log for callers that must act differently per outcome — the
    * lifecycle's resume decision. See [[orca.json.JsonFile.Read]].
    */
  def loadDetailed()(using FileSystem): JsonFile.Read[ProgressLog]

  /** Classify the log's current content, keeping its bytes for
    * [[restoreIfRemoved]]. `Left` is why a present file could not be read.
    */
  private[orca] def peek()(using FileSystem): Either[String, PeekedLog]

  /** Write back `peeked`'s bytes if the file was removed after the peek (a
    * stash removes an untracked log). No-op otherwise.
    */
  private[orca] def restoreIfRemoved(peeked: PeekedLog)(using
      WorkspaceWrite,
      FileSystem
  ): Unit

  /** Delete the file; a missing one is not an error. */
  private[orca] def remove()(using WorkspaceWrite, FileSystem): Unit

  def writeHeader(header: ProgressHeader)(using
      WorkspaceWrite,
      FileSystem
  ): Unit

  /** Upsert an entry by id: replaces an existing entry with the same id
    * in-place, or appends if no entry with that id exists. Last write wins.
    * Drops the stage's [[StageStart]]: a completed stage replays and never
    * needs its base again.
    *
    * Requires [[writeHeader]] to have been called first (a log must already
    * exist); otherwise it throws.
    */
  def upsertEntry(entry: StageEntry)(using WorkspaceWrite, FileSystem): Unit

  /** Record where this run published its work; last write wins.
    *
    * Requires [[writeHeader]] first; otherwise it throws. Does NOT commit — the
    * enclosing stage's commit carries it, so a failure teardown's `git reset
    * --hard` erases a record the stage never completed. The retry then
    * re-publishes, which is sound only as far as the forge call is idempotent:
    * `gh.createPr` hands back the PR that already exists as long as its
    * `findOpenPr` lookup locates it, and refuses otherwise.
    */
  def recordPublished(work: PublishedWork)(using
      WorkspaceWrite,
      FileSystem
  ): Unit

  /** Record the commit stage `start.id` started from, replacing any base
    * already recorded for it. Requires [[writeHeader]] first; otherwise it
    * throws. Does not commit: the next stage commit carries it.
    */
  def recordStageStart(start: StageStart)(using
      WorkspaceWrite,
      FileSystem
  ): Unit

object ProgressStore:

  /** Default OS-backed store: JSON at
    * `<workDir>/.orca/runs/<key>.progress.json`. Two unrelated prompts in the
    * same repo produce different files; rerunning the same prompt resumes the
    * same log.
    */
  def default(workDir: os.Path, key: RunKey): ProgressStore =
    OsProgressStore(workDir, key)

private class OsProgressStore(workDir: os.Path, key: RunKey)
    extends ProgressStore:

  val path: os.Path = OrcaDir.progressPath(workDir, key)

  def load()(using FileSystem): Option[ProgressLog] =
    loadDetailed() match
      case JsonFile.Read.Loaded(log) => Some(log)
      case _                         => None

  def loadDetailed()(using FileSystem): JsonFile.Read[ProgressLog] =
    JsonFile.read(path)

  private[orca] def peek()(using FileSystem): Either[String, PeekedLog] =
    JsonFile
      .readBytes(path)
      .map:
        case None        => PeekedLog.Absent
        case Some(bytes) =>
          JsonFile.decode[ProgressLog](bytes) match
            case Right(_) => PeekedLog.Parseable(bytes)
            case Left(_)  => PeekedLog.Unparseable(bytes)

  private[orca] def restoreIfRemoved(peeked: PeekedLog)(using
      ws: WorkspaceWrite,
      fs: FileSystem
  ): Unit =
    ws.check("progressStore.restoreIfRemoved")
    peeked match
      case PeekedLog.Absent           => ()
      case PeekedLog.Parseable(bytes) =>
        restoreBytesIfRemoved(bytes)
      case PeekedLog.Unparseable(bytes) =>
        restoreBytesIfRemoved(bytes)

  private def restoreBytesIfRemoved(bytes: IArray[Byte])(using
      fs: FileSystem
  ): Unit =
    if !fs.exists(path) then
      OrcaDir
        .progressFile(workDir, key)
        .replace(bytes)

  private[orca] def remove()(using ws: WorkspaceWrite, fs: FileSystem): Unit =
    ws.check("progressStore.remove")
    fs.remove(path)

  def writeHeader(header: ProgressHeader)(using
      ws: WorkspaceWrite,
      fs: FileSystem
  ): Unit =
    ws.check("progressStore.writeHeader")
    writeLog(ProgressLog(header, Nil, None, Nil))

  def upsertEntry(entry: StageEntry)(using
      ws: WorkspaceWrite,
      fs: FileSystem
  ): Unit =
    ws.check("progressStore.upsertEntry")
    writeLog(withEntry(currentLogOrThrow("upsertEntry"), entry))

  def recordPublished(work: PublishedWork)(using
      ws: WorkspaceWrite,
      fs: FileSystem
  ): Unit =
    ws.check("progressStore.recordPublished")
    writeLog(currentLogOrThrow("recordPublished").copy(published = Some(work)))

  def recordStageStart(start: StageStart)(using
      ws: WorkspaceWrite,
      fs: FileSystem
  ): Unit =
    ws.check("progressStore.recordStageStart")
    val log = currentLogOrThrow("recordStageStart")
    writeLog(
      log.copy(stageStarts =
        log.stageStarts.filterNot(_.id == start.id) :+ start
      )
    )

  /** Read-modify-write precondition for [[upsertEntry]], [[recordPublished]]
    * and [[recordStageStart]]: all require a log to already exist. Routed
    * through [[loadDetailed]] so an `Absent` log (writeHeader never ran), a
    * `Corrupt` one (a torn write or external edit mid-run) and an `Unreadable`
    * one get distinct messages.
    */
  private def currentLogOrThrow(callerName: String)(using
      FileSystem
  ): ProgressLog =
    loadDetailed() match
      case JsonFile.Read.Loaded(log) => log
      case JsonFile.Read.Absent      =>
        throw IllegalStateException(
          s"$callerName called before writeHeader: no log at $path"
        )
      case JsonFile.Read.Corrupt(reason) =>
        throw IllegalStateException(
          s"$callerName found a corrupted log at $path: $reason"
        )
      case JsonFile.Read.Unreadable(reason) =>
        throw IllegalStateException(
          s"$callerName could not read the log at $path: $reason"
        )

  private def withEntry(log: ProgressLog, entry: StageEntry): ProgressLog =
    val idx = log.entries.indexWhere(_.id == entry.id)
    val updated =
      if idx >= 0 then log.entries.updated(idx, entry)
      else log.entries :+ entry
    log.copy(
      entries = updated,
      stageStarts = log.stageStarts.filterNot(_.id == entry.id)
    )

  // Rewrite the whole file each time rather than append JSONL: the log is a
  // single structured document whose entries `withEntry` replaces in place,
  // which an append-only log can't express, and it's small and bounded so a
  // full rewrite is negligible.
  private def writeLog(log: ProgressLog)(using FileSystem): Unit =
    JsonFile.write(OrcaDir.progressFile(workDir, key), log)
