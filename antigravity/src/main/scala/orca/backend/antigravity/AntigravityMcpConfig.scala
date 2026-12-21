package orca.backend.antigravity

import orca.backend.mcp.{AskUserMcpServer, McpHost, WorkspaceMcpConfig}
import orca.json.{JsonCodec, RawJson}

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec

import scala.util.Try

/** Registers the ephemeral `ask_user` MCP server with agy for one interactive
  * turn, in `<workDir>/.agents/mcp_config.json`: agy takes no MCP servers
  * through `--settings` or a flag (agy 1.5.32, ADR 0027).
  */
private[antigravity] object AntigravityMcpConfig:

  /** agy connects to a `url` entry over Streamable HTTP. Decoding rejects any
    * other field, so only an entry of exactly this shape parses.
    */
  private case class OrcaServerEntry(url: String, timeoutSeconds: Long)
  private given entryCodec: JsonValueCodec[OrcaServerEntry] =
    JsonCodec.make(using JsonCodec.config.withSkipUnexpectedFields(false))

  /** Mirrors [[AskUserMcpServer.ToolTimeout]]. Without it agy fails a tool call
    * after 3 minutes, mid-answer (agy 1.5.32, measured 2026-12-16).
    */
  private val TimeoutSeconds: Long = AskUserMcpServer.ToolTimeout.toSeconds

  private val config = WorkspaceMcpConfig(
    dir = ".agents",
    file = "mcp_config.json",
    cli = "agy",
    entry = url =>
      RawJson(JsonCodec.writeString(OrcaServerEntry(url, TimeoutSeconds))),
    // The timeout's value is not checked, so an entry from an orca with a
    // different timeout matches.
    isOrcaEntry = raw =>
      Try(JsonCodec.readString[OrcaServerEntry](raw.value)).toOption
        .exists(entry => McpHost.isHostUrl(entry.url))
  )

  export config.register

  private[antigravity] def withOrca(content: String, mcpUrl: String): String =
    config.withOrca(content = content, mcpUrl = mcpUrl)
