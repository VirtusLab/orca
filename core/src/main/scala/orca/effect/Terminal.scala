package orca.effect

import language.experimental.captureChecking

import caps.assumeSafe

import scala.annotation.implicitNotFound
import scala.io.StdIn

/** Authority to ask the user a question at the terminal. */
@assumeSafe
@implicitNotFound(
  "No Terminal in scope: declare `(using Terminal)`, or `(using Host)` in flow code"
)
final class Terminal private (
    interactive: () -> Boolean,
    answer: String -> Option[String]
) extends caps.SharedCapability:

  /** Whether there is a user to ask. */
  def isInteractive(): Boolean = interactive()

  /** Shows `question` and returns the line the user enters, `None` at the end
    * of input.
    */
  def ask(question: String): Option[String] = answer(question)

object Terminal:
  @assumeSafe
  given fromHost(using h: Host): (Terminal^{h}) = h.terminal

  /** For wiring and tests only: safe code cannot call this. Asks on stderr, so
    * a question never lands in a redirected stdout, and reads stdin.
    * Interactive when stdin and stderr are both terminals: a question on a
    * redirected stderr would go unseen.
    */
  private[orca] def ambient: Terminal =
    new Terminal(
      () => TtyProbe.stdin() && TtyProbe.stderr(),
      question =>
        Console.err.print(question)
        Console.err.flush()
        Option(StdIn.readLine())
    )

  /** A terminal answering with `answer`, for tests. */
  private[orca] def apply(
      interactive: () -> Boolean,
      answer: String -> Option[String]
  ): Terminal = new Terminal(interactive, answer)
