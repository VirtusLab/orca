package orca.backend.gemini

import orca.OrcaFlowException
import orca.backend.SubprocessSpawn

/** How large a prompt gemini reads whole from stdin. */
private[gemini] object GeminiPrompt:

  /** gemini truncates stdin past this many bytes and runs the turn on the rest
    * (gemini-cli 0.50.0 `readStdin`).
    */
  val MaxStdinBytes: Int = 8 * 1024 * 1024

  /** The prompt is `actualBytes` on stdin, over [[MaxStdinBytes]]. */
  final case class TooLarge(actualBytes: Int)
      extends OrcaFlowException(
        s"gemini prompt is $actualBytes bytes; gemini reads at most $MaxStdinBytes bytes of stdin and would drop the rest. Shorten the prompt (or the diff or files it includes) to fit."
      )

  /** Fails if `prompt`, as [[SubprocessSpawn.sendPrompt]] writes it, is over
    * [[MaxStdinBytes]].
    */
  def checkFits(prompt: String): Either[TooLarge, Unit] =
    val bytes = SubprocessSpawn.promptBytes(prompt)
    if bytes > MaxStdinBytes then Left(TooLarge(bytes)) else Right(())
