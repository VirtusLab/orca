package orca.review

import orca.agents.AgentInput
import orca.gitref.CommitHash
import orca.json.{JsonSchemas, given}
import orca.plan.{Task, Title}
import orca.review.diff.{
  DiffCoverage,
  DiffSample,
  DiffText,
  LastSent,
  ReReviewChanges
}
import orca.util.TextUtil

import scala.compiletime.constValueTuple
import scala.deriving.Mirror

/** The field names of a case class, as the codec and the schema spell them. */
private inline def fieldNames[A](using m: Mirror.ProductOf[A]): List[String] =
  constValueTuple[m.MirroredElemLabels].productIterator.map(_.toString).toList

class ReviewLoopPromptsTest extends munit.FunSuite:

  // The template hard-wraps, so compare against whitespace-collapsed text:
  // the assertions are about the wording reaching the reviewer, not the
  // line breaks it arrives with.
  private def rendered(
      coverage: DiffCoverage = DiffCoverage.Fixed,
      task: Task = Task(Title("do the thing"), "split the list in halves"),
      userRequest: String = "add a median function"
  ): String =
    TextUtil.collapseWhitespace(
      ReviewLoopPrompts.initialReview(
        task = task,
        userRequest = userRequest,
        diff = DiffText.Inline(""),
        coverage = coverage,
        open = Nil,
        notAProblem = Nil
      )
    )

  private def reRendered(
      open: List[OpenFinding] = Nil,
      notAProblem: List[RejectedFinding] = Nil
  ): String =
    TextUtil.collapseWhitespace(
      ReviewLoopPrompts.reReview(
        ReReviewChanges.AlreadySeen(LastSent.NoteOnly(DiffSample.empty)),
        open,
        notAProblem
      )
    )

  test("initialReview asks for findings worth fixing, not hedges"):
    // The reviewer's own judgement is the only filter between a finding and the
    // fixer, so the prompt has to say what clears it.
    val prompt = rendered()
    assert(
      prompt.contains(
        "Report a finding only if you believe it should be fixed."
      ),
      prompt
    )
    assert(
      prompt.contains(
        "Do not report a hedge, a hunch you did not verify, or a style opinion."
      ),
      prompt
    )
    assert(
      prompt.contains(
        "If you verified it, report it — whether the fix is a one-line change " +
          "or a rewrite."
      ),
      prompt
    )

  test("initialReview labels the user's request and the planner's description"):
    // The labels are the point: a reviewer that can't tell the two apart can't
    // aim a finding at the planned choice rather than the code.
    val prompt = rendered()
    assert(
      prompt.contains(
        "The user's request for this run: add a median function"
      ),
      prompt
    )
    assert(
      prompt.contains(
        "The planner's description of this task: split the list in halves"
      ),
      prompt
    )

  test("initialReview drops a context section repeating the task title"):
    // Saying the same words three times is pure token cost.
    val prompt = rendered(
      task = Task(Title("add a median function"), "add a median function"),
      userRequest = "add a median function"
    )
    assert(!prompt.contains("The user's request for this run:"), prompt)
    assert(!prompt.contains("The planner's description of this task:"), prompt)

  test("both templates put unchanged code in scope when a change reaches it"):
    // The wording these replace is why the largest defect in six measured runs
    // was missed: a reviewer read the offending lines and said nothing,
    // because they were not part of the diff.
    List(rendered(), reRendered()).foreach: prompt =>
      assert(
        prompt.contains(
          "unchanged code is in scope precisely when the change alters what " +
            "it can be handed"
        ),
        prompt
      )
    // Each replaced sentence stood in one template only, so each is asserted
    // gone from the template that had it.
    assert(!rendered().contains("Focus your findings strictly on"), rendered())
    assert(
      !reRendered().contains("Stay scoped to the change set"),
      reRendered()
    )

  test("both templates ask which assumptions the change relaxes"):
    // The enumeration is spelled out once, in the initial prompt the resumed
    // conversation still holds; the re-review only adds what is new to it.
    assert(
      rendered().contains(
        "a value that could not be absent and now can, a set that was " +
          "bounded and now is not, an order or a uniqueness that was " +
          "guaranteed and now is not"
      ),
      rendered()
    )
    List(rendered(), reRendered()).foreach: prompt =>
      assert(
        prompt.contains(
          "is a finding against this change when the change is what breaks it."
        ),
        prompt
      )

  test("initialReview tells reviewers the plan is not evidence"):
    val prompt = rendered()
    assert(
      prompt.contains(
        "The task above says what was decided, not that the decision is " +
          "correct."
      ),
      prompt
    )
    assert(
      prompt.contains(
        "A deliberate or planned choice is evidence of intent, not of " +
          "correctness"
      ),
      prompt
    )

  test("the always-report list is worded once, in MandatoryCategories"):
    assertEquals(
      ReviewLoopPrompts.MandatoryCategories,
      "user data loss, silent inversion of what the user asked for, or a " +
        "blocked or hung process"
    )

  test("initialReview makes the deference-prone categories mandatory"):
    // Asserting via the constant checks the {{mandatoryCategories}}
    // placeholder was substituted; the list's wording is pinned in its own
    // test above.
    val prompt = rendered()
    assert(
      prompt.contains(
        "A finding whose consequence is " +
          ReviewLoopPrompts.MandatoryCategories +
          " must always be reported — even where the plan explicitly chose " +
          "the behaviour."
      ),
      prompt
    )
    assert(
      prompt.contains(
        "\"One-line fix\" describes cost. Never withhold or soften a " +
          "finding because the remedy is small."
      ),
      prompt
    )

  test("neither template asks for a severity"):
    // `ReviewFinding` has no such field, so a template still asking for one
    // would have the reviewer produce a value the schema rejects.
    List(rendered(), reRendered()).foreach: prompt =>
      assert(!prompt.toLowerCase.contains("severity"), prompt)

  test("initialReview names the commit the diff was sampled against"):
    // Sent alongside the diff, not instead of it: a reviewer can read the repo
    // at that commit, via the MCP tool or a shell.
    val prompt =
      rendered(coverage = DiffCoverage.Stage(CommitHash.from("abc1234")))
    assert(
      prompt.contains("everything that changed since commit abc1234"),
      prompt
    )
    assert(prompt.contains("`git_file_at` at that commit"), prompt)
    assert(prompt.contains("git show abc1234:<path>"), prompt)

  test("the open-findings block does not credit the list to the fixer"):
    // The list holds whatever any exit left open — the cap, a finding the
    // fixer never reported on — so naming the fixer would tell a reviewer most
    // of the reasons wrongly.
    val prompt = reRendered(
      List(
        OpenFinding(
          FindingId("R1.I1.1"),
          Title("rename the field"),
          OpenReason.NoFixes,
          None
        )
      )
    )
    assert(
      prompt.contains(
        "These findings were reported earlier and are still open. This is " +
          "the reason recorded for each:"
      ),
      prompt
    )
    assert(!prompt.contains("declined"), prompt)

  test("reReview carries open findings as a record, not a ruling"):
    val prompt = reRendered(
      List(
        OpenFinding(
          FindingId("R1.I1.1"),
          Title("rename the field"),
          OpenReason.Declined("the name is on our API"),
          None
        )
      )
    )
    assert(
      prompt.contains("- [R1.I1.1] rename the field: the name is on our API"),
      prompt
    )
    assert(
      prompt.contains(
        "That is a record of what happened, not a ruling. If you still " +
          "think a finding is real, report it again and say why the reason " +
          "is wrong."
      ),
      prompt
    )
    assert(prompt.contains(PlanIsNoAnswer), prompt)
    // "below" holds: the template's own copy of the list renders after this
    // block.
    assert(
      prompt.indexOf("always-report categories below") <
        prompt.indexOf(ReviewLoopPrompts.MandatoryCategories),
      prompt
    )

  test("reReview says the task is unchanged rather than repeating it"):
    // A resumed reviewer is the same conversation that got the initial prompt,
    // so the request and the description are already there — re-sending them
    // every round would cost tokens for nothing.
    val prompt = reRendered()
    assert(
      prompt.contains(
        "Everything the initial prompt said still applies: the task it " +
          "described is the same"
      ),
      prompt
    )
    assert(
      prompt.contains(
        "a planned choice is still evidence of intent and not of correctness, " +
          "fix cost is still never a reason to withhold or soften a finding, " +
          "and " +
          ReviewLoopPrompts.MandatoryCategories +
          " are still always reported."
      ),
      prompt
    )

  test("reReview checks the option taken, not that something was done"):
    // Which alternative was taken is readable from the code, so verifying it
    // needs no fixer data — the loop never sends fixed titles to reviewers.
    val prompt = reRendered()
    assert(
      prompt.contains(
        "work out from the code which one was taken, and check that that " +
          "option resolves the original concern — not merely that something " +
          "was done."
      ),
      prompt
    )

  test("the open-findings block asks for the id of a re-reported finding"):
    // A reviewer that rewords its re-report is matched to the entry only
    // through the id it names.
    val prompt = reRendered(
      List(
        OpenFinding(
          FindingId("R1.I2.3"),
          Title("leaks a handle"),
          OpenReason.NoFixes,
          None
        )
      )
    )
    assert(prompt.contains("set `reopens` to its id"), prompt)

  test("an open entry names where it points"):
    val prompt = reRendered(
      List(
        OpenFinding(
          FindingId("R1.I2.3"),
          Title("leaks a handle"),
          OpenReason.NoFixes,
          Some(Location("Foo.scala", Some(7)))
        )
      )
    )
    assert(prompt.contains("leaks a handle (at Foo.scala:7):"), prompt)

  // A caller replacing the fix or selection brief replaces only the policy;
  // the reply format the parsers depend on is sent after it regardless.
  private def fixRequestText(instructions: String): String =
    summon[AgentInput[FixRequest]].serialize(
      FixRequest(
        instructions = instructions,
        findings = Nil
      )
    )

  test("a replaced fix brief still names every field the reply must fill"):
    // The schema is what the reply is held to; a rename on one side alone
    // would leave the agent filling a field the prompt never mentions.
    val fields = fieldNames[FixOutcome]
    val schema = JsonSchemas.strict[FixOutcome].toOption.get
    val text = fixRequestText("custom brief")
    assert(fields.nonEmpty, "FixOutcome has no fields to check")
    fields.foreach: field =>
      assert(schema.contains(s"\"$field\""), s"$field missing from $schema")
      assert(text.contains(s"`$field`"), s"$field missing from: $text")

  test("the sent-back prompt gives each finding's reason"):
    val keyed = KeyedFinding.forAgent(
      0,
      FindingOrigin.Reviewer,
      List(finding("cache"), finding("retry"))
    )
    val sent = ReviewLoopPrompts.sentBack(
      List(
        SentBack(
          IdentifiedFinding(FindingId("R1.I1.1"), keyed(0)),
          SentBackReason.RuledInScope("the request needs it")
        ),
        SentBack(
          IdentifiedFinding(FindingId("R1.I1.2"), keyed(1)),
          SentBackReason.NoRuling
        )
      )
    )
    assert(
      sent.contains("- I1.1 cache: the request needs it\n") &&
        sent.contains(
          s"- I1.2 retry: ${SentBackReason.NoRuling.describe}"
        ) &&
        sent.contains("Out of scope is not an answer for them") &&
        !sent.contains("{{"),
      sent
    )

  test("a replaced scope brief still names every field the reply must fill"):
    val fields = fieldNames[ScopeRulings]
    val schema = JsonSchemas.strict[ScopeRulings].toOption.get
    val text = summon[AgentInput[ScopeRequest]].serialize(
      ScopeRequest(
        instructions = "custom brief",
        userRequest = "a request",
        task = Task(Title("t"), ""),
        changeSet = DiffText.Inline(""),
        coverage = DiffCoverage.Fixed,
        proposals = Nil
      )
    )
    assert(fields.nonEmpty, "ScopeRulings has no fields to check")
    fields.foreach: field =>
      assert(schema.contains(s"\"$field\""), s"$field missing from $schema")
      assert(text.contains(s"`$field`"), s"$field missing from: $text")

  test(
    "the default fix brief keeps the plan from excusing always-report findings"
  ):
    val brief = TextUtil.collapseWhitespace(ReviewLoopPrompts.Fix)
    assert(
      brief.contains(
        "\"The plan chose this\" is not a reason to refuse a finding whose " +
          s"consequence is ${ReviewLoopPrompts.MandatoryCategories}."
      ),
      brief
    )

  test("the default fix brief keeps the findings that are never out of scope"):
    val brief = TextUtil.collapseWhitespace(ReviewLoopPrompts.Fix)
    assert(brief.contains(NeverOutOfScope), brief)

  private val NeverOutOfScope: String =
    "A defect this run introduced is never out of scope, however much work " +
      "it needs: a failure the user could not hit before this run, including " +
      "one that was in the code but unreachable, or a flaw in what the run " +
      "wrote that isn't a failure, such as a missing test or a wrong " +
      "comment. A failure the user could " +
      "already hit, with the same result, is not introduced, even where new " +
      "code repeats it: judge it against the user's request. What this run " +
      "decided, including docs or ADRs it wrote, is not what the user asked " +
      "for: it can't put a finding out of scope."

  test(
    "the default scope brief keeps the findings that are never out of scope"
  ):
    val brief = TextUtil.collapseWhitespace(ReviewLoopPrompts.Scope)
    assert(
      brief.contains(NeverOutOfScope) && !brief.contains("{{"),
      brief
    )

  test("a replaced fix brief still asks which alternative was taken"):
    assert(
      TextUtil
        .collapseWhitespace(fixRequestText("custom brief"))
        .contains(
          "Where a finding's suggestion offers alternatives (\"do X, or " +
            "document why Y is safe\"), say which one you took, after the " +
            "title"
        )
    )

  test("a replaced selection brief still says how to name reviewers"):
    val text = summon[AgentInput[ReviewerSelectionRequest]].serialize(
      ReviewerSelectionRequest(Title("t"), Nil, Nil, "custom brief")
    )
    assert(
      text.contains("custom brief") &&
        TextUtil.collapseWhitespace(text).contains("each copied verbatim"),
      text
    )

  test("reReview says nothing about earlier findings when there are none"):
    // Same separator argument as the base-commit section above.
    val prompt = reRendered()
    assert(!prompt.contains("These findings were reported earlier"), prompt)
    assert(!prompt.contains("follow-ups for the user"), prompt)
    assert(!prompt.contains("not a problem"), prompt)
    assert(!prompt.contains("The plan chose this"), prompt)

  test("the follow-ups section lists only out-of-scope entries, with ids"):
    val prompt = reRendered(
      List(
        OpenFinding(
          FindingId("R1.I1.1"),
          Title("rename the field"),
          OpenReason.Declined("the name is on our API"),
          None
        ),
        OpenFinding(
          FindingId("R1.I1.2"),
          Title("add a cache"),
          OpenReason.OutOfScope("the user asked for a median only"),
          None
        )
      )
    )
    val followUps = prompt.substring(prompt.indexOf("follow-ups for the user"))
    assert(
      followUps.contains(
        "- [R1.I1.2] add a cache: the user asked for a median only"
      ),
      prompt
    )
    assert(!followUps.contains("R1.I1.1"), prompt)
    assert(
      prompt.indexOf("[R1.I1.2]") > prompt.indexOf("follow-ups for the user"),
      prompt
    )
    assert(
      followUps.contains("The decision is final: don't report them again."),
      prompt
    )

  private val PlanIsNoAnswer: String =
    "\"The plan chose this\" is not on its own a sufficient answer for a " +
      "finding in the always-report categories below — re-report such a " +
      "finding, unless it is a follow-up."

  test("a prompt with only follow-ups leaves out the always-report reminder"):
    val prompt = reRendered(
      List(
        OpenFinding(
          FindingId("R1.I1.2"),
          Title("add a cache"),
          OpenReason.OutOfScope("later"),
          None
        )
      )
    )
    assert(!prompt.contains(PlanIsNoAnswer), prompt)

  test("a prompt with only rejections keeps the always-report reminder"):
    val prompt = reRendered(
      notAProblem =
        List(RejectedFinding(Title("null check"), None, "never null"))
    )
    assert(prompt.contains(PlanIsNoAnswer), prompt)

  test("a not-a-problem entry shows its title, location and reason, no id"):
    val prompt = reRendered(
      notAProblem = List(
        RejectedFinding(
          Title("null check missing"),
          Some(Location("Foo.scala", Some(7))),
          "the caller never passes null"
        )
      )
    )
    assert(
      prompt.contains(
        "The fixer judged these findings not a problem, for the reason " +
          "given with each: - null check missing (at Foo.scala:7): the " +
          "caller never passes null"
      ),
      prompt
    )
    assert(!prompt.contains("- ["), prompt)

  test("a rejection matching a follow-up is not reported again"):
    val prompt = reRendered(
      open = List(
        OpenFinding(
          FindingId("R1.I1.2"),
          Title("null check"),
          OpenReason.OutOfScope("later"),
          None
        )
      ),
      notAProblem =
        List(RejectedFinding(Title("null check"), None, "never null"))
    )
    assert(
      prompt.contains("- [R1.I1.2] null check: later") &&
        prompt.contains("- null check: never null") &&
        prompt.contains(
          "If it is the same defect as a follow-up above, don't report it. " +
            "If it is the same defect as another open entry " +
            "above, set `reopens` to that entry's id; otherwise report it " +
            "as a new finding."
        ),
      prompt
    )

  test("the no-sections prompt tells the reviewer to read the files"):
    val prompt = ReviewLoopPrompts.reReview(
      ReReviewChanges.Paths(List("a.scala")),
      open = Nil,
      notAProblem = Nil
    )
    assert(prompt.contains("- a.scala"), prompt)
    assert(prompt.contains("read them directly"), prompt)

  test("the whole-delta prompt offers the sections as all that fits"):
    // Nothing counts as unchanged, so the arm below's closing list would name
    // no file; this arm says what the payload is instead.
    val prompt = ReviewLoopPrompts.reReview(
      ReReviewChanges.Sections(
        "+three\n",
        List("b.scala"),
        Nil
      ),
      open = Nil,
      notAProblem = Nil
    )
    assert(prompt.contains("as much of it as fits"), prompt)
    assert(!prompt.contains("unchanged since your previous round"), prompt)

  test("the delta prompt sends the sections and names the rest as unchanged"):
    val prompt = ReviewLoopPrompts.reReview(
      ReReviewChanges.Sections(
        "+three\n",
        List("b.scala"),
        List("a.scala")
      ),
      open = Nil,
      notAProblem = Nil
    )
    assert(prompt.contains("+three"), prompt)
    assert(prompt.contains("- a.scala"), prompt)
    assert(
      prompt.contains("unchanged since your previous round"),
      prompt
    )
