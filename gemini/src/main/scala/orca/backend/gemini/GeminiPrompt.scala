package orca.backend.gemini

import orca.OrcaFlowException
import orca.prelude.utf8Bytes

/** A composed prompt that gemini reads whole from stdin. */
private[gemini] opaque type GeminiPrompt = String

private[gemini] object GeminiPrompt:

  /** gemini truncates stdin past this many bytes and runs the turn on the rest
    * (gemini-cli 0.50.0 `readStdin`).
    */
  val MaxStdinBytes: Int = 8 * 1024 * 1024

  /** The prompt, with the newline `writeLine` appends, is `actualBytes` of
    * UTF-8, over `limitBytes`.
    */
  final case class TooLarge(actualBytes: Int, limitBytes: Int)
      extends OrcaFlowException(
        s"gemini prompt is $actualBytes bytes; gemini reads at most $limitBytes bytes of stdin and would drop the rest. Shorten the prompt (or the diff or files it includes) to fit."
      )

  /** `text` as a prompt, if it fits [[MaxStdinBytes]] once sent as a line. */
  def apply(text: String): Either[TooLarge, GeminiPrompt] =
    val bytes = utf8Bytes(text).length + 1
    if bytes > MaxStdinBytes then
      Left(TooLarge(actualBytes = bytes, limitBytes = MaxStdinBytes))
    else Right(text)

  extension (prompt: GeminiPrompt) def text: String = prompt
