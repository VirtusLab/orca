package orca.backend.gemini

import orca.OrcaFlowException
import orca.backend.TurnResources
import orca.backend.mcp.{AskUserMcpServer, McpHost}
import orca.effect.FileSystem
import orca.json.{JsonCodec, RawJson}
import orca.safe.prelude.given

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import ox.ResourceScope

import scala.util.Try

/** Registers the ephemeral `ask_user` MCP server with gemini for the lifetime
  * of one interactive turn. gemini reads MCP server config only from
  * `settings.json`, so an `mcpServers.orca` entry is merged into the
  * project-local `<workDir>/.gemini/settings.json` and removed when the turn
  * ends.
  *
  * The merge preserves the user's file: other top-level keys and other
  * `mcpServers` entries ride through verbatim. gemini intersects the
  * `mcp.allowed` lists of all settings scopes, so a user who sets one must list
  * `orca` in it.
  *
  * An entry left by a hard crash is removed by the next interactive run in the
  * same `workDir`; until then other gemini runs there see a dead `orca` server.
  * Two interactive runs in one `workDir` race on the file (ADR 0015).
  *
  * The modified file sits in the user's tree for the whole turn, so a commit
  * the agent itself makes mid-turn includes it. Orca's own stage commits run
  * after the turn's restore.
  */
private[gemini] object GeminiSettings:

  private given objCodec: JsonValueCodec[Map[String, RawJson]] =
    JsonCodec.make

  /** One `mcpServers.<name>` entry. jsoniter emits fields in declaration order,
    * so this serialises as `{"httpUrl":…,"timeout":…}`. Decoding rejects any
    * other field, so only an entry of exactly this shape parses.
    */
  private case class OrcaServerEntry(httpUrl: String, timeout: Long)
  private given entryCodec: JsonValueCodec[OrcaServerEntry] =
    JsonCodec.make(using JsonCodec.config.withSkipUnexpectedFields(false))

  /** `timeout` (ms) mirrors [[orca.backend.mcp.AskUserMcpServer.ToolTimeout]]
    * (rendered as ms/sec across backends; keep in sync). Without it gemini
    * falls back to a shorter per-server default, giving up on `ask_user`
    * mid-answer and firing a duplicate question.
    */
  private val TimeoutMillis: Long = AskUserMcpServer.ToolTimeout.toMillis

  /** Merge the orca MCP server into `<workDir>/.gemini/settings.json`, and
    * restore the prior state when the scope ends: the original bytes, or no
    * file if there was none. A failing restore is logged, not thrown. A stale
    * entry from an earlier attempt is dropped from that prior state, and a file
    * holding nothing else counts as none. A `.gemini` directory created here or
    * by that earlier attempt is removed too, unless something else was put in
    * it.
    *
    * Throws [[OrcaFlowException]] when `.gemini` or `settings.json` is a
    * symlink, before touching either.
    */
  def register(workDir: os.Path, mcpUrl: String)(using
      ResourceScope,
      FileSystem
  ): Unit =
    val dir = workDir / ".gemini"
    val file = dir / "settings.json"
    val _ = TurnResources.use(merge(dir, file, mcpUrl)):
      (prior, orcaCreatedDir) =>
        val fs = summon[FileSystem]
        prior match
          case Some(content) => fs.writeOver(file, content)
          case None          => fs.remove(file)
        if orcaCreatedDir && fs.exists(dir) && fs.list(dir).isEmpty then
          fs.remove(dir)

  /** Writes the merged `file`; returns its prior content (`None` for no file)
    * and whether orca created `dir`.
    */
  private def merge(dir: os.Path, file: os.Path, mcpUrl: String)(using
      fs: FileSystem
  ): (Option[String], Boolean) =
    refuseSymlink(dir)
    refuseSymlink(file)
    val dirExisted = fs.exists(dir)
    val fileExisted = fs.exists(file)
    val prior = if fileExisted then withoutStaleOrca(fs.read(file)) else None
    // A settings file holding only a stale entry means orca created `.gemini`.
    val orcaCreatedDir = !dirExisted || (fileExisted && prior.isEmpty)
    fs.writeOver(file, withOrca(prior.getOrElse("{}"), mcpUrl))
    (prior, orcaCreatedDir)

  /** A committed `.gemini` symlink would redirect the write outside the working
    * tree, e.g. into the user's global `~/.gemini`. `isLink` does not follow
    * links, so each path component is checked on its own.
    */
  private def refuseSymlink(path: os.Path)(using fs: FileSystem): Unit =
    if fs.isLink(path) then
      throw new OrcaFlowException(
        s"$path is a symlink — refusing to register orca's ask_user MCP " +
          "server through it. Replace it with a regular file or directory, or " +
          "run the gemini turn autonomously."
      )

  /** Inject `mcpServers.<ServerName> = {httpUrl, timeout}` into the top-level
    * settings object, preserving every other key.
    */
  private[gemini] def withOrca(content: String, mcpUrl: String): String =
    // Serialized through a typed codec, not interpolated, so a URL containing
    // `"` or `\` stays valid JSON.
    val entry = RawJson(
      JsonCodec.writeString(OrcaServerEntry(mcpUrl, TimeoutMillis))
    )
    val top = JsonCodec.readString[Map[String, RawJson]](content)
    val servers = mcpServers(top) + (AskUserMcpServer.ServerName -> entry)
    JsonCodec.writeString(
      top + ("mcpServers" -> RawJson(JsonCodec.writeString(servers)))
    )

  /** The settings without an `orca` entry that [[withOrca]] wrote; `None` when
    * nothing else is left. The content is returned verbatim when there is no
    * such entry, and re-serialized compactly otherwise. An `orca` entry of any
    * other shape is the user's own and is kept.
    */
  private[gemini] def withoutStaleOrca(content: String): Option[String] =
    val top = JsonCodec.readString[Map[String, RawJson]](content)
    val servers = mcpServers(top)
    if !servers.get(AskUserMcpServer.ServerName).exists(isOrcaEntry) then
      Some(content)
    else
      val rest = servers - AskUserMcpServer.ServerName
      val stripped =
        if rest.isEmpty then top - "mcpServers"
        else top + ("mcpServers" -> RawJson(JsonCodec.writeString(rest)))
      Option.when(stripped.nonEmpty)(JsonCodec.writeString(stripped))

  private def mcpServers(top: Map[String, RawJson]): Map[String, RawJson] =
    top
      .get("mcpServers")
      .map(raw => JsonCodec.readString[Map[String, RawJson]](raw.value))
      .getOrElse(Map.empty)

  /** Whether `raw` has the shape [[withOrca]] writes, pointing at an
    * [[McpHost]]. The timeout's value is not checked, so an entry from an orca
    * with a different timeout matches.
    */
  private def isOrcaEntry(raw: RawJson): Boolean =
    Try(JsonCodec.readString[OrcaServerEntry](raw.value)).toOption
      .exists(entry => McpHost.isHostUrl(entry.httpUrl))
