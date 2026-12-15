package orca.mcp

import language.experimental.captureChecking

import caps.assumeSafe
import chimp.protocol.ToolContent
import chimp.server.{
  McpServer,
  NoStructuredOutput,
  ServerContext,
  ServerTool,
  ToolResult
}
import com.github.plokhotnyuk.jsoniter_scala.core.{
  JsonReaderException,
  readFromString
}
import io.circe.Decoder
import orca.effect.Network
import orca.json.JsonData
import ox.Ox
import ox.either.catching
import sttp.shared.Identity

import scala.concurrent.duration.FiniteDuration

// The chimp MCP-server operations safe code uses.

/** An MCP tool whose input is decoded through its [[orca.json.JsonData]] codec.
  * A tool captures what its handler captures.
  */
@assumeSafe
abstract class Tool[I](val name: String, val description: String)(using
    val input: JsonData[I]
):
  def handle(in: I): Result

  /** This tool with each call's result computed by `f`, which receives the
    * original call.
    */
  private[orca] def around(f: (() => Result) => Result): Tool[I]^{this, f} =
    new Tool[I](name, description):
      def handle(in: I): Result = f(() => Tool.this.handle(in))

/** What a [[Tool]] call returns: text contents, flagged as an error or not. */
@assumeSafe
type Result = ToolResult[NoStructuredOutput]

@assumeSafe
def tool[I](name: String, description: String)(
    handler: I => Result
)(using JsonData[I]): Tool[I]^{handler} =
  new Tool[I](name, description):
    def handle(in: I): Result = handler(in)

@assumeSafe
def text(text: String): Result =
  ToolResult.text(text)
@assumeSafe
def error(message: String): Result =
  ToolResult.error(message)
@assumeSafe
def fromEither(result: Either[String, String]): Result =
  ToolResult.fromEither(result)

/** `result` with `f` applied to each of its text contents. */
@assumeSafe
def mapText(result: Result)(f: String => String): Result =
  result.copy(content = result.content.map:
    case t: ToolContent.Text => t.copy(text = f(t.text))
    case other               => other)

/** The path [[serve]] serves at. */
@assumeSafe
val endpointPath: String = "mcp"

/** Serves `tools` over MCP's HTTP transport at `/`[[endpointPath]], as
  * [[orca.effect.Network.serveLocal]] does, and returns the port.
  */
@assumeSafe
private[orca] def serve[C^](
    tools: List[Tool[?]^{C}],
    requestTimeout: FiniteDuration
)(using
    Ox,
    Network
): Int =
  val endpoint =
    McpServer(tools = tools.map(serverTool(_))).endpoint(List(endpointPath))
  summon[Network].serveLocal(List(endpoint), requestTimeout)

private def serverTool[I](
    t: Tool[I]^
): ServerTool[I, NoStructuredOutput, Identity, ServerContext[Identity]] =
  chimp.server
    .tool(t.name)
    .description(t.description)
    .input[I](using t.input.schema, decoder(t.input))
    .handle(t.handle)

// jsoniter appends a multi-line buffer dump to its messages; the agent gets
// the first line.
private def decoder[I](jd: JsonData[I]): Decoder[I] =
  Decoder.decodeJson.emap: json =>
    readFromString[I](json.noSpaces)(using jd.codec)
      .catching[JsonReaderException]
      .left
      .map(e =>
        Option(e.getMessage)
          .flatMap(_.linesIterator.nextOption())
          .getOrElse(e.toString)
      )
