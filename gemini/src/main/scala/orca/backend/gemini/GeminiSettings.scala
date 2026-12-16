package orca.backend.gemini

import orca.backend.mcp.{AskUserMcpServer, McpHost, WorkspaceMcpConfig}
import orca.json.{JsonCodec, RawJson}

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec

import scala.util.Try

/** Registers the ephemeral `ask_user` MCP server with gemini for the lifetime
  * of one interactive turn. gemini reads MCP server config only from
  * `settings.json`, so the entry goes into the project-local
  * `<workDir>/.gemini/settings.json` (ADR 0015).
  *
  * gemini intersects the `mcp.allowed` lists of all settings scopes, so a user
  * who sets one must list `orca` in it.
  */
private[gemini] object GeminiSettings:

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

  private val config = WorkspaceMcpConfig(
    dir = ".gemini",
    file = "settings.json",
    cli = "gemini",
    // Serialized through a typed codec, not interpolated, so a URL containing
    // `"` or `\` stays valid JSON.
    entry = url =>
      RawJson(JsonCodec.writeString(OrcaServerEntry(url, TimeoutMillis))),
    // The timeout's value is not checked, so an entry from an orca with a
    // different timeout matches.
    isOrcaEntry = raw =>
      Try(JsonCodec.readString[OrcaServerEntry](raw.value)).toOption
        .exists(entry => McpHost.isHostUrl(entry.httpUrl))
  )

  export config.register

  private[gemini] def withOrca(content: String, mcpUrl: String): String =
    config.withOrca(content = content, mcpUrl = mcpUrl)
