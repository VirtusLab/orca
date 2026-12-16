package orca.backend.mcp

import orca.OrcaFlowException
import orca.backend.TurnResources
import orca.effect.FileSystem
import orca.json.{JsonCodec, RawJson}
import orca.prelude.given

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import ox.ResourceScope

/** Registers the ephemeral `ask_user` MCP server for one interactive turn of a
  * CLI that reads MCP servers only from a JSON file in the workspace: an
  * `mcpServers.orca` entry is merged into `<workDir>/<dir>/<file>` and removed
  * when the turn ends.
  *
  * The merge preserves the user's file: other top-level keys and other
  * `mcpServers` entries ride through verbatim.
  *
  * An entry left by a hard crash is removed by the next interactive run in the
  * same `workDir`; until then other runs of the CLI there see a dead `orca`
  * server. Two interactive runs in one `workDir` race on the file.
  *
  * The modified file sits in the user's tree for the whole turn, so a commit
  * the agent itself makes mid-turn includes it. Orca's own stage commits run
  * after the turn's restore.
  *
  * @param dir
  *   the directory under `workDir` holding the file, e.g. `.gemini`
  * @param cli
  *   the CLI's name, for error messages
  * @param entry
  *   the `mcpServers.orca` value pointing at an MCP URL
  * @param isOrcaEntry
  *   whether a value has the shape `entry` writes, pointing at an [[McpHost]];
  *   an `orca` entry of any other shape is the user's own and is kept
  */
private[backend] final class WorkspaceMcpConfig(
    dir: String,
    file: String,
    cli: String,
    entry: String => RawJson,
    isOrcaEntry: RawJson => Boolean
):
  import WorkspaceMcpConfig.objCodec

  /** Merge the orca MCP server into the file, and restore the prior state when
    * the scope ends: the original bytes, or no file if there was none. A
    * failing restore is logged, not thrown. A stale entry from an earlier
    * attempt is dropped from that prior state, and a file holding nothing else
    * counts as none. A directory created here or by that earlier attempt is
    * removed too, unless something else was put in it.
    *
    * Throws [[OrcaFlowException]] when the directory or the file is a symlink,
    * before touching either.
    */
  def register(workDir: os.Path, mcpUrl: String)(using
      ResourceScope,
      FileSystem
  ): Unit =
    val dirPath = workDir / dir
    val filePath = dirPath / file
    val _ =
      TurnResources.use(
        merge(dirPath = dirPath, filePath = filePath, mcpUrl = mcpUrl)
      ): (prior, orcaCreatedDir) =>
        val fs = summon[FileSystem]
        prior match
          case Some(content) => fs.writeOver(filePath, content)
          case None          => fs.remove(filePath)
        if orcaCreatedDir && fs.exists(dirPath) && fs.list(dirPath).isEmpty
        then fs.remove(dirPath)

  /** Inject `mcpServers.orca` into the top-level object of `content`,
    * preserving every other key.
    */
  def withOrca(content: String, mcpUrl: String): String =
    val top = JsonCodec.readString[Map[String, RawJson]](content)
    val servers =
      WorkspaceMcpConfig.mcpServers(top) +
        (AskUserMcpServer.ServerName -> entry(mcpUrl))
    JsonCodec.writeString(
      top + ("mcpServers" -> RawJson(JsonCodec.writeString(servers)))
    )

  /** `content` without an `orca` entry that [[withOrca]] wrote; `None` when
    * nothing else is left. The content is returned verbatim when there is no
    * such entry, and re-serialized compactly otherwise.
    */
  private def withoutStaleOrca(content: String): Option[String] =
    val top = JsonCodec.readString[Map[String, RawJson]](content)
    val servers = WorkspaceMcpConfig.mcpServers(top)
    if !servers.get(AskUserMcpServer.ServerName).exists(isOrcaEntry) then
      Some(content)
    else
      val rest = servers - AskUserMcpServer.ServerName
      val stripped =
        if rest.isEmpty then top - "mcpServers"
        else top + ("mcpServers" -> RawJson(JsonCodec.writeString(rest)))
      Option.when(stripped.nonEmpty)(JsonCodec.writeString(stripped))

  /** Writes the merged `filePath`; returns its prior content (`None` for no
    * file) and whether orca created `dirPath`.
    */
  private def merge(dirPath: os.Path, filePath: os.Path, mcpUrl: String)(using
      fs: FileSystem
  ): (Option[String], Boolean) =
    refuseSymlink(dirPath)
    refuseSymlink(filePath)
    val dirExisted = fs.exists(dirPath)
    val fileExisted = fs.exists(filePath)
    val prior =
      if fileExisted then withoutStaleOrca(content = fs.read(filePath))
      else None
    // A file holding only a stale entry means orca created the directory.
    val orcaCreatedDir = !dirExisted || (fileExisted && prior.isEmpty)
    fs.writeOver(
      filePath,
      withOrca(content = prior.getOrElse("{}"), mcpUrl = mcpUrl)
    )
    (prior, orcaCreatedDir)

  /** A committed symlink would redirect the write outside the working tree,
    * e.g. into the user's global CLI config. `isLink` does not follow links, so
    * each path component is checked on its own.
    */
  private def refuseSymlink(path: os.Path)(using fs: FileSystem): Unit =
    if fs.isLink(path) then
      throw new OrcaFlowException(
        s"$path is a symlink — refusing to register orca's ask_user MCP " +
          "server through it. Replace it with a regular file or directory, or " +
          s"run the $cli turn autonomously."
      )

private[backend] object WorkspaceMcpConfig:

  private given objCodec: JsonValueCodec[Map[String, RawJson]] =
    JsonCodec.make

  private def mcpServers(top: Map[String, RawJson]): Map[String, RawJson] =
    top
      .get("mcpServers")
      .map(raw => JsonCodec.readString[Map[String, RawJson]](raw.value))
      .getOrElse(Map.empty)
