package orca.backend.cursor

import scala.util.Try

/** Where the Cursor profile `cursor-agent` uses keeps its chats:
  * `CURSOR_CONFIG_DIR`, else `$XDG_CONFIG_HOME/cursor`, else `~/.cursor`.
  */
private[orca] object CursorProfile:

  def chatsRoot(
      workDir: os.Path,
      env: String => Option[String],
      home: os.Path
  ): os.Path =
    // Cursor resolves relative profile paths from the launched process's cwd.
    lazy val cwd = Try(workDir.toNIO.toRealPath()).getOrElse(workDir.toNIO)
    def configuredPath(key: String): Option[os.Path] =
      env(key)
        .filter(_.trim.nonEmpty)
        .map(path => os.Path(cwd.resolve(path).normalize()))
    val configDir = configuredPath("CURSOR_CONFIG_DIR")
      .orElse(configuredPath("XDG_CONFIG_HOME").map(_ / "cursor"))
      .getOrElse(home / ".cursor")
    configDir / "chats"

  /** [[chatsRoot]] from the process environment and home directory. */
  def chatsRoot(workDir: os.Path): os.Path =
    chatsRoot(workDir, sys.env.get, os.home)
