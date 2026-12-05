package orca.lifecycle

import orca.effect.Terminal

/** What setup does with a working tree holding uncommitted or untracked files
  * (ADR 0018 §2.5) — the outcome of [[DirtyTreePolicy.decide]].
  */
private[orca] enum DirtyTreeChoice:
  /** Stash everything, so the run starts from committed content. */
  case Stash

  /** Leave the files in place, for the flow to work on and commit. */
  case Keep

  /** Refuse to start, before anything in the tree is touched. */
  case Abort

/** The run facts [[DirtyTreePolicy.decide]] reads. Named rather than four bare
  * arguments in a row, so a transposed one cannot silently invert the decision.
  */
private[lifecycle] case class DirtyTreeFacts(
    // Presence, NOT resumability: a corrupt log is present but resumes nothing
    // (`bindBranch` warns and starts fresh from it). Both cases must still
    // start from a clean tree — the stash is the only thing that reverts a
    // broken in-progress edit of the log to its committed content.
    ownLogPresent: Boolean,
    skipBranch: Boolean,
    keepChanges: Boolean,
    dirtyCount: Int
)

/** The dirty-tree decision, separated from the git and event machinery that
  * carries it out so every cell of it is testable without a repository or a
  * terminal.
  */
private[orca] object DirtyTreePolicy:

  /** Which of [[DirtyTreeChoice]] applies, given the run's facts.
    *
    * Only one case is open enough to ask the user about: a FRESH run, with a
    * dirty tree, that named neither `--keep-changes` nor `--skip-branch` (both
    * already say "keep"). Everything else is settled by the facts alone — which
    * is what keeps an unattended run unattended.
    *
    * The terminal is consulted only in that one case, so a settled run never
    * probes for one or reads stdin.
    */
  def decide(facts: DirtyTreeFacts)(using
      terminal: Terminal
  ): DirtyTreeChoice =
    if facts.ownLogPresent then DirtyTreeChoice.Stash
    else if facts.skipBranch || facts.keepChanges then DirtyTreeChoice.Keep
    else if facts.dirtyCount == 0 then DirtyTreeChoice.Stash
    else if terminal.isInteractive() then ask(facts.dirtyCount)
    else DirtyTreeChoice.Stash

  /** A numbered menu naming `dirtyCount`, asked until [[parse]] accepts the
    * answer: an unrecognized one must not silently pick the stash default
    * against the user's intent.
    *
    * It writes to the terminal outside the event renderer, which otherwise owns
    * the cursor. That is safe because it runs before any stage or setup
    * activity raises the status row. The read blocks uninterruptibly, so a fork
    * failing elsewhere in the run's scope waits for the answer.
    */
  private def ask(dirtyCount: Int)(using Terminal): DirtyTreeChoice =
    val menu =
      s"$dirtyCount uncommitted/untracked file(s) in the working tree:\n" +
        "  1) stash them and start from a clean tree (default)\n" +
        "  2) keep them in place for the flow to work on (if the flow fails " +
        "before its first commit, kept changes to tracked files are lost)\n" +
        "  3) abort\n"
    askUntilParsed(menu + ChoicePrompt)

  private val ChoicePrompt = "choice [1]: "

  @scala.annotation.tailrec
  private def askUntilParsed(question: String)(using
      terminal: Terminal
  ): DirtyTreeChoice =
    parse(terminal.ask(question)) match
      case Some(choice) => choice
      case None         =>
        askUntilParsed(
          "unrecognized answer — enter 1, 2, or 3\n" + ChoicePrompt
        )

  /** One menu answer: "1"/"2"/"3" name their entries; an empty line and the end
    * of input mean the stash default, matching what a headless run does. Any
    * other answer is `None` — unrecognized, to re-ask.
    */
  private[lifecycle] def parse(
      answer: Option[String]
  ): Option[DirtyTreeChoice] =
    answer.map(_.trim) match
      case None | Some("") | Some("1") => Some(DirtyTreeChoice.Stash)
      case Some("2")                   => Some(DirtyTreeChoice.Keep)
      case Some("3")                   => Some(DirtyTreeChoice.Abort)
      case Some(_)                     => None
