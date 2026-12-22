package orca.review

import orca.agents.AgentInput
import orca.json.{JsonData, given}

/** The fix instruction plus the findings handed to the coding agent each round.
  */
private[review] case class FixRequest(
    instructions: String,
    findings: List[KeyedFinding]
) derives JsonData

/** A finding paired with the key the scope arbiter and the fixer are asked to
  * echo for it. Minted per agent when a round's findings are collected, then
  * used by both the display and the prompts, so what they name in their prose
  * ("Duplicate of 4f9c2a1b.R1.I2.1") is what the reader saw on screen.
  */
private[review] case class KeyedFinding(
    key: String,
    origin: FindingOrigin,
    finding: ReviewFinding
) derives JsonData

/** Who reported a finding: a reviewer, or a gate. */
private[review] enum FindingOrigin derives JsonData:
  case Reviewer
  case Gate(source: GateSource)

private[review] object KeyedFinding:
  /** Mint the keys for one agent's findings in a round:
    * `<loop tag>.R<round>.I<agent>.<n>`, naming one finding across the whole
    * run ([[LoopTag]]).
    *
    * The fixer copies a key exactly where it would paraphrase a title;
    * [[FixOutcome.reconcile]] resolves echoes against them. Numbering runs per
    * agent rather than across the round so a key is fixed before the round's
    * agents run: they report in any order, and each one's findings are shown as
    * soon as it finishes.
    */
  def forAgent(
      round: ReviewRound,
      agentIndex: Int,
      origin: FindingOrigin,
      findings: List[ReviewFinding]
  ): List[KeyedFinding] =
    findings.zipWithIndex.map((finding, n) =>
      KeyedFinding(
        s"${round.loop.value}.R${round.number}.I${agentIndex + 1}.${n + 1}",
        origin,
        finding
      )
    )

private[review] object FixRequest:
  given AgentInput[FixRequest] with
    def serialize(r: FixRequest): String =
      val formatted =
        r.findings.map(k => renderFinding(k.key, k.finding)).mkString("\n\n")
      // No `stripMargin`: a reviewer's description or suggestion can carry
      // markdown tables and `|`-margin blocks, which it would eat.
      s"${r.instructions}\n\n${FixOutcome.ReplyFormat}\n\n" +
        s"Findings to fix:\n$formatted"

  /** One finding as the fixer sees it. Deliberately not [[formatFinding]], the
    * display rendering: the fixer needs the description, which the screen form
    * omits.
    */
  private[review] def renderFinding(
      key: String,
      finding: ReviewFinding
  ): String =
    // Exhaustive destructure: a new `ReviewFinding` field stops compiling here
    // until this prompt decides what to do with it.
    val ReviewFinding(title, description, location, suggestion, _) = finding
    val lines = List(
      Some(s"$key $title"),
      locationLine(location),
      Option.when(description.nonEmpty)(indented(description)),
      suggestion.map(s => s"    suggestion: $s")
    )
    lines.flatten.mkString("\n")

  /** Every line indented, not just the first: a reviewer's description can run
    * to several paragraphs, and an unindented continuation reads as a new block
    * ahead of the `suggestion:` line below it.
    */
  private def indented(text: String): String =
    text.linesIterator
      .map(line => if line.isEmpty then line else s"    $line")
      .mkString("\n")
