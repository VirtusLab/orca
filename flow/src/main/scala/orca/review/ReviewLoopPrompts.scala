package orca.review

import orca.gitref.CommitHash
import orca.plan.Task
import orca.review.diff.{DiffCoverage, DiffText, LastSent, ReReviewChanges}
import orca.util.PromptResource

/** Default prompt fragments for the helpers in this package. Each `val` is the
  * replaceable instruction block the helper sends as part of its LLM call; a
  * reply format the helper parses is appended to it regardless. Override via
  * the helper's `instructions` parameter, wrapping a default to extend it:
  *
  * {{{
  * reviewAndFixLoop(
  *   coderSession = coderSession,
  *   reviewers = allReviewers(claude),
  *   task = task,
  *   fixInstructions = ReviewLoopPrompts.Fix +
  *     "\n\nIf you delete a test, mention it in the reason."
  * )
  * }}}
  *
  * Source text lives in `src/main/resources/orca/review/prompts/`.
  */
object ReviewLoopPrompts:

  /** Used by [[ReviewerSelector.agentDriven]] to decide which reviewers to run
    * for a given task.
    */
  val SelectReviewers: String =
    PromptResource.load("/orca/review/prompts/select-reviewers.md")

  /** Used by [[lint]] to fold a shell-lint's combined output into a
    * `ReviewResult`. Override when the lint produces unusual shapes the default
    * phrasing doesn't fit.
    */
  val SummariseLint: String =
    PromptResource.load("/orca/review/prompts/summarise-lint.md")

  /** The always-report categories, worded once and substituted into the prompts
    * at init; [[openFindingsBlock]] back-references the copy the review
    * templates render below it.
    */
  private[review] val MandatoryCategories: String =
    "user data loss, silent inversion of what the user asked for, or a " +
      "blocked or hung process"

  /** How a reply names a finding it answers, worded once for the fixer and the
    * scope arbiter.
    */
  private[review] val EchoByKey: String =
    "Identify each finding by the key that starts its line (`I1.1`, `I1.2`, " +
      "…),\nfollowed by its title: `I2.1 The widget leaks a file handle`. The " +
      "key is how the\nfinding is matched back, so copy it exactly."

  /** What can never be out of scope, worded once for the fixer and the scope
    * arbiter.
    */
  private val NeverOutOfScope: String =
    "A defect this run introduced is never out of scope, however much work " +
      "it needs: a failure the user could not hit before this run, including " +
      "one that was in the code but unreachable, or a flaw in what the run " +
      "wrote that isn't a failure, such as a missing test or a wrong " +
      "comment. A failure the user could " +
      "already hit, with the same result, is not introduced, even where new " +
      "code repeats it: judge it against the user's request. " +
      "What this run decided, including docs or " +
      "ADRs it wrote, is not what the user asked for: it can't put a finding " +
      "out of scope."

  /** Used by [[reviewAndFixLoop]]'s fix step: when to fix a finding and which
    * of the three refusals — declined, out of scope, not a problem — fits one
    * it won't fix.
    */
  val Fix: String =
    PromptResource
      .load("/orca/review/prompts/fix.md")
      .replace("{{mandatoryCategories}}", MandatoryCategories)
      .replace("{{neverOutOfScope}}", NeverOutOfScope)

  /** Used by the scope arbiter that checks a fix turn's out-of-scope verdicts
    * against the user's request ([[reviewAndFixLoop]]'s `scopeArbiter`).
    */
  val Scope: String =
    PromptResource
      .load("/orca/review/prompts/scope.md")
      .replace("{{neverOutOfScope}}", NeverOutOfScope)

  private val SentBackTemplate: String =
    PromptResource.load("/orca/review/prompts/scope-sent-back.md")

  /** The fix request's instructions for findings the scope arbiter sent back:
    * each one's key, title and why it is back.
    */
  private[review] def sentBack(findings: List[SentBack]): String =
    PromptResource.render(
      SentBackTemplate,
      "rulings" -> findings
        .map(s =>
          s"- ${s.finding.keyed.key} ${oneLine(s.finding.finding.title.value)}: " +
            oneLine(s.why.describe)
        )
        .mkString("\n")
    )

  private val InitialReviewTemplate: String =
    PromptResource
      .load("/orca/review/prompts/initial-review.md")
      .replace("{{mandatoryCategories}}", MandatoryCategories)

  /** Initial reviewer call: pin the agent to the supplied diff so it doesn't
    * fan out across the whole project. The same prompt template is used for
    * every reviewer; the reviewer's identity comes from its system prompt.
    *
    * `task` and `userRequest` render as separately labelled sections under the
    * task title.
    *
    * `coverage` says what the diff covers, and names the commit `diff` was
    * sampled against when there is one. The base is sent alongside the diff,
    * never instead of it: it only lets a reviewer read the repo at that commit,
    * and a reviewer with no way to do so is unaffected.
    *
    * `open` and `notAProblem` matter for a reviewer first activated after round
    * one, and for a loop handed an earlier review's record — see
    * [[reviewAndFixLoop]].
    */
  private[review] def initialReview(
      task: Task,
      userRequest: String,
      diff: DiffText,
      coverage: DiffCoverage,
      open: List[OpenFinding],
      notAProblem: List[RejectedFinding]
  ): String =
    PromptResource.render(
      InitialReviewTemplate,
      "taskTitle" -> task.title.value,
      "taskContext" -> taskContext(task, userRequest),
      "diffIntro" -> diffIntro(coverage),
      "diffBlock" -> diffBlock(diff),
      "baseNote" -> baseNote(coverage.base),
      "openFindings" -> openFindingsBlock(open, notAProblem)
    )

  /** The sentence introducing the initial diff: what the change set covers. A
    * caller-supplied diff says nothing about how far back it reaches.
    */
  private def diffIntro(coverage: DiffCoverage): String =
    coverage match
      case DiffCoverage.Stage(_) =>
        "Diff (everything this task has changed since its stage began, " +
          s"committed or not). $GitDiffHeadWarning:"
      case DiffCoverage.Since(start) =>
        s"Diff (everything changed since commit ${start.short}, reaching back " +
          s"past the current stage, committed or not). $GitDiffHeadWarning:"
      case DiffCoverage.Fixed => "Diff (the change set under review):"

  private val GitDiffHeadWarning: String =
    "Do not use `git diff HEAD` instead — it does not show work that has " +
      "been committed"

  /** The task's context as labelled sections under the title: what the user
    * asked for, then the planner's description of this task. Both are short
    * prose, so they go in whole.
    *
    * Each section carries its own leading blank line, as [[baseNote]] does. A
    * section that is blank, or that repeats the title, is dropped — a flow with
    * no planning stage has neither to add.
    */
  private def taskContext(task: Task, userRequest: String): String =
    List(
      "The user's request for this run" -> userRequest,
      "The planner's description of this task" -> task.description
    ).flatMap((label, text) =>
      addedText(text = text, shown = task.title.value)
        .map(t => s"\n\n$label:\n\n$t")
    ).mkString

  /** `text` trimmed, or `None` when it is blank or repeats `shown`, which the
    * prompt already holds.
    */
  private[review] def addedText(text: String, shown: String): Option[String] =
    Option(text.trim).filter(t => t.nonEmpty && t != shown.trim)

  /** The base commit as a paragraph after the diff, carrying its own leading
    * blank line so the section disappears without a trace when there is no base
    * — the template writes `{{diffBlock}}{{baseNote}}` with no separator of its
    * own.
    */
  private def baseNote(base: Option[CommitHash]): String =
    base.fold(""): sha =>
      s"\n\nThe diff above is everything that changed since commit $sha. To " +
        "see what the diff doesn't show, read a file as it was before the " +
        s"change: `git_file_at` at that commit, or `git show $sha:<path>` if " +
        "you have a shell. What you review is still the diff; the base " +
        "commit is there for evidence, not for widening your scope."

  private val ReReviewTemplate: String =
    PromptResource
      .load("/orca/review/prompts/re-review.md")
      .replace("{{mandatoryCategories}}", MandatoryCategories)

  /** Continuation prompt for a reviewer's session on rounds after the first.
    * The session already holds the reviewer's earlier findings and every change
    * set it has been sent, so `changes` carries only what is new to it —
    * including the base commit, which the initial prompt named and this one
    * therefore doesn't repeat.
    *
    * `open` is every finding still open, each with the reason recorded for it,
    * and `notAProblem` every finding the fixer rejected as not a problem — see
    * [[reviewAndFixLoop]].
    */
  private[review] def reReview(
      changes: ReReviewChanges,
      open: List[OpenFinding],
      notAProblem: List[RejectedFinding]
  ): String =
    PromptResource.render(
      ReReviewTemplate,
      "changes" -> changesBlock(changes),
      "openFindings" -> openFindingsBlock(open, notAProblem)
    )

  /** What earlier rounds left behind, as paragraphs after the change set,
    * carrying their own leading blank line for the same reason as [[baseNote]]:
    * the findings still open, the follow-ups (open findings decided out of
    * scope), and the findings the fixer rejected as not a problem — each part
    * omitted when empty.
    *
    * Worded as a record of what happened rather than a verdict on the finding:
    * showing the fixer's reasoning lets a reviewer reassess each earlier
    * finding on its own and challenge a refusal that still matters — except a
    * follow-up, which is final.
    *
    * Open entries lead with their [[FindingId]], the only place ids are shown:
    * a reviewer names it in `reopens` so a re-report is matched to the entry
    * however it is worded. Not-a-problem entries have no id — nothing tracks
    * them, so a re-report is a new finding.
    */
  private def openFindingsBlock(
      open: List[OpenFinding],
      notAProblem: List[RejectedFinding]
  ): String =
    val (followUps, otherOpenFindings) = open.partition(_.reason.isFollowUp)
    val refused = otherOpenFindings.nonEmpty || notAProblem.nonEmpty
    List(
      Option.when(otherOpenFindings.nonEmpty)(
        otherOpenFindingsPart(otherOpenFindings)
      ),
      Option.when(followUps.nonEmpty)(followUpsPart(followUps)),
      Option.when(notAProblem.nonEmpty)(notAProblemPart(notAProblem)),
      Option.when(refused)(PlanIsNoAnswer)
    ).flatten.map("\n\n" + _).mkString

  private def otherOpenFindingsPart(open: List[OpenFinding]): String =
    "These findings were reported earlier and are still open. This is the " +
      s"reason recorded for each:\n\n${openFindingLines(open)}" +
      "\n\nIf you report one of them again, however you word it, set " +
      "`reopens` to its id (the text in its brackets)." +
      "\n\nThat is a record of what happened, not a ruling. If you still " +
      "think a finding is real, report it again and say why the reason is " +
      "wrong."

  private def followUpsPart(followUps: List[OpenFinding]): String =
    "These findings were decided out of scope: real, but outside what the " +
      "user asked for, and recorded as follow-ups for the user. This is the " +
      s"reason recorded for each:\n\n${openFindingLines(followUps)}" +
      "\n\nThe decision is final: don't report them again."

  private def notAProblemPart(notAProblem: List[RejectedFinding]): String =
    val lines = notAProblem
      .map(r => s"- ${entry(r.entryLine)}")
      .mkString("\n")
    "The fixer judged these findings not a problem, for the reason given with " +
      s"each:\n\n$lines\n\nIf you think one is real, report it again and " +
      "say why the reason is wrong. If it is the same defect as a follow-up " +
      "above, don't report it. If it is the same defect as " +
      "another open entry above, set `reopens` to that entry's id; otherwise " +
      "report it as a new finding."

  // Applies to the still-open and not-a-problem entries above; a follow-up is
  // final.
  private val PlanIsNoAnswer: String =
    "\"The plan chose this\" is not on its own a sufficient answer for a " +
      "finding in the always-report categories below — re-report such a " +
      "finding, unless it is a follow-up."

  /** One bullet per entry: id, title, where it points, reason — each on one
    * line.
    */
  private def openFindingLines(open: List[OpenFinding]): String =
    open
      .map: f =>
        s"- [${f.id.value}] ${entry(f.entryLine)}"
      .mkString("\n")

  private def entry(line: EntryLine): String =
    val where = line.location.fold("")(l => s" (at ${l.text})")
    s"${line.title}$where: ${line.reason}"

  private def changesBlock(changes: ReReviewChanges): String =
    changes match
      case ReReviewChanges.Updated(diff) =>
        "Diff (the change set under review, re-sampled from the same baseline " +
          "as your initial diff, so it includes the fixer's edits whether or " +
          s"not they were committed). $GitDiffHeadWarning:\n\n${inlineDiffBlock(diff)}"
      case ReReviewChanges.Paths(paths) =>
        "The change set under review is too large to include here. These " +
          "files have changed since the baseline of your initial diff — read " +
          s"them directly. $GitDiffHeadWarning:\n\n" +
          ReReviewChanges.pathsListing(paths)
      case ReReviewChanges.Sections(sections, _, Nil) =>
        "The change set under review is too large to include whole. Below is " +
          "as much of it as fits; any file it does not show is named after " +
          s"it. $GitDiffHeadWarning:\n\n${inlineDiffBlock(sections)}"
      case ReReviewChanges.Sections(sections, _, unchanged) =>
        "The change set under review is too large to include whole. Below is " +
          "the part of it that changed since your previous round; any file " +
          s"that part does not show is named after it. $GitDiffHeadWarning:\n\n" +
          s"${inlineDiffBlock(sections)}\n\nThe rest of the change " +
          "set is unchanged since your previous round — you need not re-read " +
          s"it:\n\n${ReReviewChanges.unchangedListing(unchanged)}"
      case ReReviewChanges.AlreadySeen(LastSent.Inline(_)) =>
        "No new change set this round — the diff already in this conversation " +
          "is the one under review. Check the code itself to see whether your " +
          "earlier findings still stand."
      case ReReviewChanges.AlreadySeen(LastSent.SectionsOnly(_)) =>
        "No new change set this round — the diff sections already in this " +
          "conversation still describe the change set. Check the code itself " +
          "to see whether your earlier findings still stand."
      case ReReviewChanges.AlreadySeen(LastSent.PathsOnly(_)) =>
        "No new change set this round — the file list already in this " +
          "conversation still describes the change set. Re-read those files " +
          "to see whether your earlier findings still stand."
      case ReReviewChanges.AlreadySeen(LastSent.NoteOnly(_)) =>
        "No change set could be sampled this round either. Do not conclude " +
          "that nothing changed — check the code the task describes to see " +
          "whether your earlier findings still stand."

  /** The diff, or a pointer to the file holding it. */
  private[review] def diffBlock(text: DiffText): String =
    text match
      case DiffText.Inline(diff) => inlineDiffBlock(diff)
      case DiffText.InFile(path) =>
        s"The complete diff is in `$path` — read it first."

  /** The diff as a fenced block, or a note when nothing could be sampled. An
    * empty sample means the loop couldn't describe the change, not that none
    * was made (ADR 0011), so the note has to say so.
    */
  private def inlineDiffBlock(diff: String): String =
    if LastSent.nothingToShow(diff) then
      "(no change set could be sampled — do not conclude that nothing " +
        "changed; inspect the code the task describes)"
    else s"```diff\n$diff\n```"
