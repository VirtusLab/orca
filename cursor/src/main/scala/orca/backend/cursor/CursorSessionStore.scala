package orca.backend.cursor

import orca.concurrency.{fork, supervised, timeoutOption, useInScope}
import orca.effect.{FileSystem, Processes}
import orca.prelude.{DurationInt, NonFatal, UTF_8, discard, md5, given}
import orca.subprocess.CliRunner

import scala.concurrent.duration.FiniteDuration

/** Read-only lookup of Cursor's persisted history:
  * `<chatsRoot>/<checkout key>/<session id>/store.db`, where `chatsRoot` comes
  * from `CursorProfile` and the checkout key from [[checkoutChats]].
  */
private[orca] object CursorSessionStore:

  private val UuidPattern: String =
    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"

  def validId(id: String): Boolean = id.matches(UuidPattern)

  /** `workDir`'s chats under `chatsRoot`. Cursor keys them by the lowercase MD5
    * of the checkout's canonical path, so a symlinked checkout (or macOS's
    * `/var`) finds the physical checkout's history. `None` when `workDir` is
    * not an existing directory.
    */
  def checkoutChats(workDir: os.Path, chatsRoot: os.Path)(using
      fs: FileSystem
  ): Option[os.Path] =
    try
      val canonical = fs.realPath(workDir)
      Option.when(fs.isDir(canonical)):
        chatsRoot / md5(canonical.toString.getBytes(UTF_8))
          .map(b => f"${b & 0xff}%02x")
          .mkString
    catch case NonFatal(_) => None

  /** Session `id`'s store under `checkoutChats`; `None` for a non-UUID id. */
  def database(checkoutChats: os.Path, id: String): Option[os.Path] =
    Option.when(validId(id))(checkoutChats / id / "store.db")

  /** Whether `database` holds a conversation, checked with `sqlite3` within
    * `timeout`. Anything unverifiable — a missing file, a missing `sqlite3`, a
    * failed or slow query — reads as `false`.
    */
  def resumable(
      database: os.Path,
      workDir: os.Path,
      cli: CliRunner,
      timeout: FiniteDuration = 10.seconds
  )(using fs: FileSystem, procs: Processes): Boolean =
    try fs.isFile(database) && query(database, workDir, cli, timeout)
    catch case NonFatal(_) => false

  private def query(
      database: os.Path,
      workDir: os.Path,
      cli: CliRunner,
      timeout: FiniteDuration
  )(using Processes): Boolean =
    // Immutable mode ignores WAL-only history and never creates a store.
    // EXISTS bounds the result without reading conversation contents.
    val argv = Seq(
      "sqlite3",
      "-batch",
      "-noheader",
      "-readonly",
      "-init",
      "/dev/null",
      database.toNIO.toUri.toASCIIString + "?mode=ro&immutable=1",
      "SELECT EXISTS (SELECT 1 FROM meta WHERE key = '0') AND EXISTS (SELECT 1 FROM blobs);"
    )
    timeoutOption(timeout):
      supervised:
        val process = useInScope(cli.spawnPiped(argv, cwd = workDir)): p =>
          p.destroyForciblyTree()
          p.waitForExit().discard
        process.closeStdin()
        val stdout = fork(process.stdoutLines.toList)
        val stderr = fork(process.stderrLines.foreach(_ => ()))
        val exitCode = process.waitForExit()
        val lines = stdout.join()
        stderr.join()
        exitCode == 0 && lines == List("1")
    .contains(true)

  def missingHistory(workDir: os.Path): String =
    s"no persisted Cursor history could be verified for $workDir; " +
      "install sqlite3 on PATH if unavailable, then retry; if history is missing " +
      "or unverified, rerun Orca in that checkout to re-seed the conversation"
