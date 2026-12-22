package orca.shell.flows

import orca.review.DefaultMaxFixTurns
import orca.shell.OrcaBuild
import ox.par

class BuiltInFlowsTest extends munit.FunSuite:

  private val resourcePrefix = "/orca/shell/flows/"

  private def resourceText(name: String): String =
    val stream = getClass.getResourceAsStream(resourcePrefix + name)
    assert(stream != null, s"missing resource $name")
    try
      new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    finally stream.close()

  private def indexNames: List[String] =
    resourceText("index").linesIterator.filter(_.nonEmpty).toList

  test("the generated index lists the built-in flows"):
    assertEquals(
      indexNames.sorted,
      List(
        "epics.sc",
        "implement.sc",
        "quick.sc",
        "resolve.sc",
        "review.sc"
      )
    )

  test("every indexed flow resource is readable and non-empty"):
    indexNames.foreach(name => assert(resourceText(name).trim.nonEmpty, name))

  test("every fix-loop call in a flow states the cap it runs under"):
    // Each call states the cap instead of inheriting it, so a reader of the flow
    // knows which cap the run used. `reviewThenFix` is one pass and takes no
    // cap, so it is not counted — a cap written into one of those calls shows up
    // here as a cap too many. `flows/` is outside scalafmt's scope, hence the
    // loose spacing allowed in the regex. Counting per file is a heuristic, not
    // a per-call proof: it catches a call added without a cap, but not two caps
    // on one of two calls.
    val calls = "\\breviewAndFixLoop\\(".r
    val caps = "maxFixTurns\\s*=\\s*\\d+".r
    val counted = indexNames.map: name =>
      val text = resourceText(name)
      (name, calls.findAllIn(text).size, caps.findAllIn(text).size)
    assert(counted.exists(_._2 > 0), "no flow calls the fix loop any more")
    assertEquals(counted.filter((_, calls, caps) => calls != caps), Nil)

  /** The flows that plan a prompt into tasks. Each reviews a task in one pass
    * and then reviews the whole run in a loop — the two halves are one shape,
    * pinned as an exact set below.
    */
  private val taskBasedFlows: List[String] = List(
    "epics.sc",
    "implement.sc",
    "resolve.sc"
  )

  test("a single-pass task review always comes with a whole-run final review"):
    // Coupled, not optional: a flow that reviews each task in one pass takes
    // the fixer's word for those fixes, and the final review is what checks
    // them. Either half alone — a single pass with nothing verifying it, or a
    // task loop where the shape says one pass — is the regression to catch, so
    // both sets are pinned exactly rather than existentially.
    assertEquals(
      indexNames.filter(resourceText(_).contains("reviewThenFix(")).sorted,
      taskBasedFlows
    )
    assertEquals(
      indexNames.filter(resourceText(_).contains("\"Final review\"")).sorted,
      taskBasedFlows
    )

  /** The call starting at `open` in `text`, cut at its own closing paren. */
  private def callAt(text: String, open: Int): String =
    val from = text.indexOf('(', open)
    var depth = 0
    var i = from
    while i < text.length && (i == from || depth > 0) do
      text(i) match
        case '(' => depth += 1
        case ')' => depth -= 1
        case _   => ()
      i += 1
    assert(
      depth == 0,
      s"the call at $open never closes — the scan counts every paren, a " +
        "string's or a comment's included"
    )
    text.substring(open, i)

  /** The text of the `reviewAndFixLoop(...)` call following a flow's `"Final
    * review"` stage, cut at the call's own closing paren so the pins below
    * can't be satisfied by some other call in the file.
    */
  private def finalReviewCall(name: String): String =
    val text = resourceText(name)
    val stage = text.indexOf("\"Final review\"")
    assert(stage >= 0, s"$name has no final review stage")
    val open = text.indexOf("reviewAndFixLoop(", stage)
    assert(open >= 0, s"$name's final review does not call reviewAndFixLoop")
    callAt(text, open)

  test("a flow's final review reviews the whole run"):
    // `diff = ReviewDiff.WholeRun` is what makes the stage a whole-run review
    // rather than an empty stage-scoped one — a "Final review" stage without
    // it reviews nothing. Pinned inside the final-review call itself, so it
    // can't be satisfied by another call in the file.
    taskBasedFlows.foreach: name =>
      val call = finalReviewCall(name)
      assert(call.contains("diff = ReviewDiff.WholeRun"), s"$name: $call")

  /** The cap every whole-run final review states. Above `DefaultMaxFixTurns`
    * because nothing reviews again after that loop: what it leaves open ships,
    * listed in the PR.
    */
  private val FinalReviewCap: Int = 5

  private val statedCap = "maxFixTurns\\s*=\\s*(\\d+)".r

  test("the final-review cap exceeds the library default"):
    assert(
      FinalReviewCap > DefaultMaxFixTurns,
      s"the final-review cap ($FinalReviewCap) must exceed the default " +
        s"($DefaultMaxFixTurns): nothing reviews again after that loop"
    )

  test("every final review states the final-review cap"):
    // Pinned inside the final-review call itself, so a cap stated elsewhere in
    // the file can't satisfy it.
    taskBasedFlows.foreach: name =>
      val stated =
        statedCap.findAllMatchIn(finalReviewCall(name)).map(_.group(1)).toList
      assertEquals(stated, List(FinalReviewCap.toString), name)

  test("every cap outside a final review is the library default, spelled out"):
    // Each flow writes the number instead of inheriting it, so raising
    // `DefaultMaxFixTurns` fails here until the flows follow.
    val outside = indexNames
      .map: name =>
        val text = resourceText(name)
        val rest =
          if taskBasedFlows.contains(name) then
            text.replace(finalReviewCall(name), "")
          else text
        name -> statedCap.findAllMatchIn(rest).map(_.group(1)).toList
      .filter((_, stated) => stated.nonEmpty)
    assert(outside.nonEmpty, "no flow states a cap outside a final review")
    outside.foreach: (name, stated) =>
      assertEquals(stated.distinct, List(DefaultMaxFixTurns.toString), name)

  /** Whether `name`'s `openPrIfGitHub(...)` call ends the block it sits in:
    * every non-blank line after its closing paren is indented less than the
    * line the call starts on. Covers a flow that calls it last in a match arm.
    */
  private def prStepEndsItsBlock(name: String): Boolean =
    val text = resourceText(name)
    val open = text.lastIndexOf("openPrIfGitHub(")
    val lineStart = text.lastIndexOf('\n', open) + 1
    val indent = text.substring(lineStart).takeWhile(_ == ' ').length
    val after = text.substring(open + callAt(text, open).length)
    after.linesIterator
      .drop(1) // the rest of the call's closing line
      .filter(_.trim.nonEmpty)
      .forall(_.takeWhile(_ == ' ').length < indent)

  /** The flows that finish with [[orca.pr.openPrIfGitHub]]. */
  private val bestEffortPrFlows = List(
    "epics.sc",
    "implement.sc",
    "quick.sc",
    "resolve.sc"
  )

  test("every code-producing flow takes the best-effort PR step"):
    // An exact set, so a code-producing flow that drops the step shows up
    // here, and so does a `review.sc` that grows a PR step it should not have.
    // No flow opens its PR another way: the GitHub-requiring step, or a bare
    // `gh.createPr` that writes its own body and records its own handle.
    assertEquals(
      indexNames.filter(resourceText(_).contains("openPrIfGitHub(")).sorted,
      bestEffortPrFlows
    )
    val otherPrSteps = List("openPrFromBranch(", "gh.createPr(")
    assertEquals(
      indexNames.filter(n => otherPrSteps.exists(resourceText(n).contains)),
      Nil
    )

  test("the best-effort PR step ends its flow's block"):
    // "Ends with", not merely "calls": the step pushes the branch and describes
    // it from the whole branch diff, so a call placed above the final review
    // would summarise work the review then keeps changing.
    bestEffortPrFlows.foreach: name =>
      assert(prStepEndsItsBlock(name), name)

  test("every flow that opens a PR hands it what its review left open"):
    // The whole point of the required `openFindings` parameter: a flow that
    // drops it opens a PR saying nothing about the findings it shipped. The
    // argument must be the review stage's own value — `OpenFindings.empty`
    // satisfies the compiler and is exactly the regression to catch.
    bestEffortPrFlows.foreach: name =>
      val text = resourceText(name)
      assert(text.contains("openFindings = openFindings"), name)
      assert(text.contains("val openFindings = stage("), name)

  /** Each loop that gets an earlier review's results: the flow, the text its
    * `reviewAndFixLoop(...)` call follows, and the results it is handed.
    */
  private val reviewHandoffs: List[(String, String, String)] = List(
    ("implement.sc", "\"Final review\"", "taskReviews"),
    ("resolve.sc", "\"Final review\"", "taskReviews"),
    ("epics.sc", "\"epic-fixer\"", "taskReviews"),
    ("epics.sc", "\"Final review\"", "epicReviews")
  )

  /** Whether `call` passes `priorReviews = value` on a line of its own, so a
    * commented-out argument does not count.
    */
  private def passesPriorReviews(call: String, value: String): Boolean =
    call.linesIterator.exists(
      _.trim.stripSuffix(",") == s"priorReviews = $value"
    )

  reviewHandoffs.foreach: (name, anchor, results) =>
    test(s"$name's loop after $anchor gets the earlier reviews"):
      val text = resourceText(name)
      val at = text.indexOf(anchor)
      assert(at >= 0, s"$name has no $anchor")
      val open = text.indexOf("reviewAndFixLoop(", at)
      assert(open >= 0, s"$name has no reviewAndFixLoop after $anchor")
      val call = callAt(text, open)
      assert(
        passesPriorReviews(call = call, value = results),
        s"expected `priorReviews = $results` in $call"
      )

  private def withTempHome(body: os.Path => Unit): Unit =
    val home = os.temp.dir(prefix = "orca-built-in-flows-test")
    try body(home)
    finally os.remove.all(home)

  test(
    "extracted (release) creates the flows once, unchanged on a second call"
  ):
    withTempHome: home =>
      val dir =
        BuiltInFlows.extracted(home / ".cache", OrcaBuild.Release("0.0.18"))
      assert(os.isDir(dir))
      val expectedNames = indexNames.sorted
      assertEquals(os.list(dir).map(_.last).toList.sorted, expectedNames)
      val mtimesBefore = expectedNames.map(n => n -> os.mtime(dir / n)).toMap

      val _ =
        BuiltInFlows.extracted(home / ".cache", OrcaBuild.Release("0.0.18"))

      val mtimesAfter = expectedNames.map(n => n -> os.mtime(dir / n)).toMap
      assertEquals(mtimesAfter, mtimesBefore)

  test("extracted (snapshot) rewrites the dep pin and injects ivy2Local"):
    withTempHome: home =>
      val runningVersion = "0.0.18+5-abc123"
      val dir = BuiltInFlows.extracted(
        home / ".cache",
        OrcaBuild.Snapshot(runningVersion)
      )
      val content = os.read(dir / "implement.sc")
      val lines = content.linesIterator.toList
      val depLineIdx = lines.indexWhere(_.startsWith("//> using dep "))
      assert(depLineIdx >= 0, "expected a using-dep line")
      assertEquals(
        lines(depLineIdx),
        s"""//> using dep "org.virtuslab::orca:$runningVersion""""
      )
      assertEquals(lines(depLineIdx + 1), "//> using repository ivy2Local")

  test("extracted (snapshot) leaves a complete directory untouched"):
    withTempHome: home =>
      val build = OrcaBuild.Snapshot("0.0.18+9-def456")
      val dir = BuiltInFlows.extracted(home / ".cache", build)
      // The inode changes if a file is replaced, even by an equal one.
      def inodes: Map[os.Path, AnyRef] =
        os.list(dir)
          .map(f => f -> java.nio.file.Files.getAttribute(f.toNIO, "unix:ino"))
          .toMap
      val before = inodes

      assertEquals(BuiltInFlows.extracted(home / ".cache", build), dir)

      assertEquals(inodes, before)

  test("extractTo gives different content under one parent its own directory"):
    withTempHome: home =>
      val first = BuiltInFlows.extractTo(home, Map("a.sc" -> "old"))
      val second = BuiltInFlows.extractTo(home, Map("a.sc" -> "new"))

      assertEquals(os.read(first / "a.sc"), "old")
      assertEquals(os.read(second / "a.sc"), "new")

  test("extractTo recovers from an extraction stopped halfway through a file"):
    withTempHome: home =>
      object Stopped extends RuntimeException
      val flows = Map("a.sc" -> "complete content")
      var published = Seq.empty[os.Path]
      var retried = Map.empty[String, String]

      val _ = intercept[Stopped.type]:
        BuiltInFlows.extractTo(
          home,
          flows,
          (file, content) =>
            os.write.over(file, content.take(4))
            published = os.walk(home).filter(_.last == "a.sc")
            // Retried before throwing: a killed process runs no cleanup.
            val dir = BuiltInFlows.extractTo(home, flows)
            retried = os.list(dir).map(f => f.last -> os.read(f)).toMap
            throw Stopped
        )

      assertEquals(published, Seq.empty)
      assertEquals(retried, flows)

  test("extractTo adds the files a killed extraction didn't reach"):
    withTempHome: home =>
      val flows = Map("a.sc" -> "a", "b.sc" -> "b")
      val dir = BuiltInFlows.extractTo(home, flows)
      val _ = os.remove(dir / "b.sc")

      assertEquals(BuiltInFlows.extractTo(home, flows), dir)

      assertEquals(os.list(dir).map(f => f.last -> os.read(f)).toMap, flows)

  test("concurrent extractions each get a complete directory"):
    val flows = (1 to 5).map(i => s"$i.sc" -> s"flow $i").toMap
    // Repeated from an empty home, as the race is only in the first extraction.
    (1 to 50).foreach: _ =>
      withTempHome: home =>
        val seen = par(
          Seq.fill(8)(() =>
            val dir = BuiltInFlows.extractTo(home, flows)
            os.list(dir).map(f => f.last -> os.read(f)).toMap
          )
        )
        assertEquals(seen.distinct, Seq(flows))
