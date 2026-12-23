package orca.review

import orca.agents.AgentInput
import orca.json.{JsonData, given}

/** The fix instruction plus the findings handed to the coding agent each round.
  */
private[review] case class FixRequest(
    instructions: String,
    findings: List[IdentifiedFinding]
) derives JsonData

private[review] object FixRequest:
  given AgentInput[FixRequest] with
    def serialize(r: FixRequest): String =
      val formatted =
        r.findings.map(renderFinding).mkString("\n\n")
      // No `stripMargin`: a reviewer's description or suggestion can carry
      // markdown tables and `|`-margin blocks, which it would eat.
      s"${r.instructions}\n\n${FixOutcome.ReplyFormat}\n\n" +
        s"Findings to fix:\n$formatted"

  /** One finding as the fixer sees it. Deliberately not [[formatFinding]], the
    * display rendering: the fixer needs the description, which the screen form
    * omits.
    */
  private[review] def renderFinding(identified: IdentifiedFinding): String =
    // Exhaustive destructure: a new `ReviewFinding` field stops compiling here
    // until this prompt decides what to do with it.
    val ReviewFinding(title, description, location, suggestion, _) =
      identified.finding
    val lines = List(
      Some(s"${identified.id.value} $title"),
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
