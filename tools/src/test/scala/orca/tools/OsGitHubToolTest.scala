package orca.tools

import orca.effect.Processes
import orca.testkit.Effects.given
import orca.{OrcaFlowException, WorkspaceWrite}
import orca.events.{OrcaEvent, OrcaListener}
import orca.testkit.prHandle
import orca.subprocess.{
  CliCall,
  CliResult,
  CliRunner,
  PipedCliProcess,
  StubCliRunner
}
import ox.either.orThrow
import ox.scheduling.Schedule

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

class OsGitHubToolTest extends munit.FunSuite:

  // Tests exercise gated gh mutators directly; mint the workspace-write token
  // once for the whole suite (package `orca.tools` can reach `WorkspaceWrite.unsafe`).
  private given WorkspaceWrite = WorkspaceWrite.unsafe

  private def stubGh(response: CliResult): (StubCliRunner, OsGitHubTool) =
    val cli = new StubCliRunner(response)
    (cli, new OsGitHubTool(cli, os.pwd, pollInterval = 10.millis))

  private class CapturingListener extends OrcaListener:
    private val seen = new ConcurrentLinkedQueue[OrcaEvent]()
    def onEvent(event: OrcaEvent): Unit = { val _ = seen.add(event) }
    def events: List[OrcaEvent] = seen.asScala.toList

  /** A `CliRunner` that returns each response in turn (the last repeats), for
    * tests that need consecutive `run` calls to differ — e.g. fail then
    * succeed. Records every call so tests can assert on args. Only `run` is
    * exercised here.
    */
  private class SequencedCliRunner(responses: List[CliResult])
      extends CliRunner:
    private val next = new AtomicInteger(0)
    private val callsCount = new AtomicInteger(0)
    private val recordedCalls: AtomicReference[List[CliCall]] =
      AtomicReference(Nil)
    def callCount: Int = callsCount.get()
    def calls: List[CliCall] = recordedCalls.get().reverse
    def run(
        args: Seq[String],
        stdin: String,
        env: Map[String, String],
        cwd: os.Path
    )(using Processes): CliResult =
      val _ = callsCount.incrementAndGet()
      val _ =
        recordedCalls.updateAndGet(cs =>
          CliCall(args.toList, stdin, env, cwd) :: cs
        )
      responses(math.min(next.getAndIncrement(), responses.size - 1))
    def spawnPiped(
        args: Seq[String],
        env: Map[String, String],
        cwd: os.Path
    )(using Processes): PipedCliProcess =
      throw new UnsupportedOperationException("not supported in this stub")

  private val samplePr =
    prHandle("https://github.com/acme/widgets/pull/42")

  /** Responses for a `createPr` call: the leading `git symbolic-ref` resolving
    * the head branch (`feat`), then the given `gh pr create` result, then any
    * further responses (e.g. `gh pr list` on the already-exists path).
    */
  private def createPrRunner(
      createResult: CliResult,
      rest: CliResult*
  ): SequencedCliRunner =
    new SequencedCliRunner(
      CliResult(0, "refs/heads/feat\n", "") +: createResult +: rest.toList
    )

  // ── availability ─────────────────────────────────────────────────────────

  // An `availability()` probe runs `git ls-remote --get-url origin`, then
  // `gh auth token`, then `gh repo view` — in that order. The repo gh reports
  // is deliberately not the one in the origin path: the probe answers with the
  // repository gh resolved, which is the one `gh pr create` would target.
  private val repoViewJson =
    """{"url":"https://ghe.example.com/acme/widgets"}"""

  private val originGhe =
    CliResult(0, "https://ghe.example.com/acme/widgets.git\n", "")
  private val originGitHub =
    CliResult(0, "https://github.com/acme/widgets.git\n", "")
  private val tokenPresent = CliResult(0, "gho_token\n", "")

  /** A tool whose probe never retries, so a failing gh answers at once. */
  private def probeGh(cli: CliRunner): OsGitHubTool =
    new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate.maxRetries(0))

  /** A tool whose probe retries twice, with no delay. */
  private def retryingProbeGh(cli: CliRunner): OsGitHubTool =
    new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate.maxRetries(2))

  test("availability retries a repo view that fails once on the network"):
    val cli = new SequencedCliRunner(
      List(
        originGhe,
        tokenPresent,
        CliResult(1, "", "dial tcp: lookup ghe.example.com: no such host"),
        CliResult(0, repoViewJson, "")
      )
    )
    assertEquals(
      retryingProbeGh(cli).availability(),
      GitHubAvailability.Available(
        host = "ghe.example.com",
        owner = "acme",
        repo = "widgets"
      )
    )
    assertEquals(cli.callCount, 4) // one failed repo view, then success

  test("availability answers a missing credential with exactly one gh call"):
    // No credential is a local fact: a retry could not change it, so the user
    // is not kept waiting through the backoff before the one-line answer.
    val cli = new SequencedCliRunner(
      List(
        originGitHub,
        CliResult(1, "", "no oauth token found for github.com\n")
      )
    )
    assertEquals(
      retryingProbeGh(cli).availability(),
      GitHubAvailability.Unavailable(
        GitHubUnavailable.Unreachable(
          "github.com",
          "no oauth token found for github.com"
        )
      )
    )
    assertEquals(cli.calls.count(_.args.head == "gh"), 1)

  test("availability does not retry a repo view gh answers with HTTP 404"):
    val cli = new SequencedCliRunner(
      List(
        originGitHub,
        tokenPresent,
        CliResult(1, "", "gh: Not Found (HTTP 404)")
      )
    )
    assertEquals(
      retryingProbeGh(cli).availability(),
      GitHubAvailability.Unavailable(
        GitHubUnavailable.Unreachable("github.com", "gh: Not Found (HTTP 404)")
      )
    )
    assertEquals(cli.callCount, 3)

  test("availability refuses the port gh names, as PrHandle would"):
    // Available would promise a PR whose handle `PrHandle.fromUrl` then
    // refuses; the probe answers that the host is unsupported instead.
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, "https://ghe.example.com:8443/acme/widgets.git\n", ""),
        tokenPresent,
        CliResult(
          0,
          """{"url":"https://ghe.example.com:8443/acme/widgets"}""",
          ""
        )
      )
    )
    val reason = probeGh(cli).availability() match
      case GitHubAvailability.Unavailable(
            GitHubUnavailable.Unreachable("ghe.example.com", reason)
          ) =>
        reason
      case other => fail(s"expected Unreachable, got: $other")
    assert(reason.contains("https://ghe.example.com:8443/acme/widgets"), reason)

  test("availability folds gh's multi-line reason onto one line"):
    // gh reports over several lines; the reason lands in a single Step, which
    // a newline would tear.
    val cli = new SequencedCliRunner(
      List(
        originGitHub,
        tokenPresent,
        CliResult(
          1,
          "",
          "GraphQL: Could not resolve to a Repository with the name " +
            "'acme/widgets'.\n  (repository)\n"
        )
      )
    )
    assertEquals(
      probeGh(cli).availability(),
      GitHubAvailability.Unavailable(
        GitHubUnavailable.Unreachable(
          "github.com",
          "GraphQL: Could not resolve to a Repository with the name " +
            "'acme/widgets'. (repository)"
        )
      )
    )

  test("availability answers with the repository gh resolved, not the origin"):
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, "git@ghe.example.com:acme/widgets-old.git\n", ""),
        tokenPresent,
        CliResult(0, repoViewJson, "")
      )
    )
    assertEquals(
      probeGh(cli).availability(),
      GitHubAvailability.Available(
        host = "ghe.example.com",
        owner = "acme",
        repo = "widgets"
      )
    )

  test("availability asks git for origin's URL, then gh about its host"):
    // `git ls-remote --get-url` answers with the URL git would actually use
    // (an `insteadOf` alias resolved), and the credential is asked for on the
    // host taken out of it.
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, "git@ghe.example.com:acme/widgets-old.git\n", ""),
        tokenPresent,
        CliResult(0, repoViewJson, "")
      )
    )
    val _ = probeGh(cli).availability()
    assertEquals(
      cli.calls.map(_.args),
      List(
        List("git", "ls-remote", "--get-url", "origin"),
        List("gh", "auth", "token", "--hostname", "ghe.example.com"),
        List("gh", "repo", "view", "--json", "url")
      )
    )

  test(
    "availability reports NotGitHub when gh has no credential for a non-GitHub host"
  ):
    // gh only ever logs in to GitHub, so a host it holds nothing for is taken
    // to be something else — here, GitLab.
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, "git@gitlab.com:acme/widgets.git\n", ""),
        CliResult(1, "", "no oauth token found for gitlab.com")
      )
    )
    assertEquals(
      probeGh(cli).availability(),
      GitHubAvailability.Unavailable(GitHubUnavailable.NotGitHub("gitlab.com"))
    )

  test("availability reports NoHost for a remote with no host at all"):
    // A clone from a local path. The remote itself is the answer, and gh is
    // never asked about it.
    val cli = new SequencedCliRunner(
      List(CliResult(0, "/srv/repos/widgets.git\n", ""))
    )
    assertEquals(
      probeGh(cli).availability(),
      GitHubAvailability.Unavailable(
        GitHubUnavailable.NoHost("/srv/repos/widgets.git")
      )
    )
    assertEquals(cli.callCount, 1)

  test("availability reports NoRemote when origin is unset"):
    // `git ls-remote --get-url` echoes the name back, exit 0, for a remote
    // that is not there.
    val cli = new SequencedCliRunner(List(CliResult(0, "origin\n", "")))
    assertEquals(
      probeGh(cli).availability(),
      GitHubAvailability.Unavailable(GitHubUnavailable.NoRemote)
    )

  test("availability names the next action when a failing gh says nothing"):
    // The reason must not come back empty — it is the whole diagnostic the
    // user gets.
    val cli = new SequencedCliRunner(
      List(originGitHub, CliResult(1, "", ""))
    )
    val reason = probeGh(cli).availability() match
      case GitHubAvailability.Unavailable(
            GitHubUnavailable.Unreachable("github.com", reason)
          ) =>
        reason
      case other => fail(s"expected Unreachable, got: $other")
    assert(reason.contains("gh auth login --hostname github.com"), reason)

  test(
    "availability reports Unreachable on a gh repo view payload it cannot read"
  ):
    val cli = new SequencedCliRunner(
      List(originGitHub, tokenPresent, CliResult(0, "not json", ""))
    )
    val reason = probeGh(cli).availability() match
      case GitHubAvailability.Unavailable(
            GitHubUnavailable.Unreachable("github.com", reason)
          ) =>
        reason
      case other => fail(s"expected Unreachable, got: $other")
    assert(reason.contains("gh repo view"), reason)

  test("availability reports Unreachable when gh repo view names an http URL"):
    // `PrHandle.fromUrl` parses https only, so a host promised as Available
    // here would break `createPr` after the PR was already opened.
    val cli = new SequencedCliRunner(
      List(
        originGhe,
        tokenPresent,
        CliResult(0, """{"url":"http://ghe.example.com/acme/widgets"}""", "")
      )
    )
    val reason = probeGh(cli).availability() match
      case GitHubAvailability.Unavailable(
            GitHubUnavailable.Unreachable("ghe.example.com", reason)
          ) =>
        reason
      case other => fail(s"expected Unreachable, got: $other")
    assert(reason.contains("https://<host>/<owner>/<repo>"), reason)

  test(
    "availability reports GitUnusable, not NoRemote, when git cannot be run"
  ):
    // A git that will not start says nothing about the remotes, so the answer
    // must not send the user to add an origin the checkout may well have.
    val cli = new CliRunner:
      def run(
          args: Seq[String],
          stdin: String,
          env: Map[String, String],
          cwd: os.Path
      )(using Processes): CliResult =
        throw new java.io.IOException("Cannot run program \"git\"")
      def spawnPiped(
          args: Seq[String],
          env: Map[String, String],
          cwd: os.Path
      )(using Processes): PipedCliProcess =
        throw new UnsupportedOperationException("not supported in this stub")
    val reason = probeGh(cli).availability() match
      case GitHubAvailability.Unavailable(
            GitHubUnavailable.GitUnusable(reason)
          ) =>
        reason
      case other => fail(s"expected GitUnusable, got: $other")
    assert(reason.contains("Cannot run program \"git\""), reason)

  test("availability reports Unreachable off github.com when gh cannot be run"):
    // A gh that will not start says nothing about the host, so it must not be
    // read as "this host is not GitHub" — the next action is installing gh.
    // The arm does not look at the host, so this stands for github.com too.
    val cli = new CliRunner:
      def run(
          args: Seq[String],
          stdin: String,
          env: Map[String, String],
          cwd: os.Path
      )(using Processes): CliResult =
        // What `os.proc` throws for a binary that is not on the PATH.
        if args.headOption.contains("gh") then
          throw new java.io.IOException("Cannot run program \"gh\"")
        else CliResult(0, "git@ghe.example.com:acme/widgets.git\n", "")
      def spawnPiped(
          args: Seq[String],
          env: Map[String, String],
          cwd: os.Path
      )(using Processes): PipedCliProcess =
        throw new UnsupportedOperationException("not supported in this stub")
    val reason = probeGh(cli).availability() match
      case GitHubAvailability.Unavailable(
            GitHubUnavailable.Unreachable("ghe.example.com", reason)
          ) =>
        reason
      case other => fail(s"expected Unreachable, got: $other")
    assert(reason.contains("could not run gh"), reason)
    assert(reason.contains("cli.github.com"), reason)

  test("createPr resolves the current branch and passes it as --head"):
    val cli = createPrRunner(
      CliResult(0, "https://github.com/acme/widgets/pull/42\n", "")
    )
    val gh = new OsGitHubTool(cli, os.pwd)
    val _ = gh.createPr("feat: hi", "hello").orThrow
    // gh must be given the branch symbolic-ref resolved, so pin the order.
    assertEquals(
      cli.calls.map(_.args.take(2)),
      List(Seq("git", "symbolic-ref"), Seq("gh", "pr"))
    )
    val args = cli.calls.last.args
    assert(args.containsSlice(Seq("gh", "pr", "create")))
    assert(args.containsSlice(Seq("--title", "feat: hi")))
    assert(args.containsSlice(Seq("--body", "hello")))
    assert(args.containsSlice(Seq("--head", "feat")))

  test("createPr passes --draft only for a draft PR"):
    def createArgs(readiness: Option[PrReadiness]): Seq[String] =
      val cli = createPrRunner(
        CliResult(0, "https://github.com/acme/widgets/pull/42\n", "")
      )
      val _ = new OsGitHubTool(cli, os.pwd)
        .createPr("feat: hi", "hello", readiness)
        .orThrow
      cli.calls.last.args
    assert(createArgs(Some(PrReadiness.Draft)).contains("--draft"))
    assert(!createArgs(Some(PrReadiness.Ready)).contains("--draft"))
    assert(!createArgs(None).contains("--draft"))

  test("createPr leaves an existing PR alone, whatever the readiness"):
    val cli = createPrRunner(
      CliResult(1, "", "a pull request for branch \"feat\" already exists"),
      CliResult(
        0,
        "[{\"number\":42,\"url\":\"https://github.com/acme/widgets/pull/42\"}]",
        ""
      )
    )
    val pr = new OsGitHubTool(cli, os.pwd)
      .createPr("feat: hi", "hello", Some(PrReadiness.Draft))
      .orThrow
    assertEquals(pr, samplePr)
    // Only the create and the lookup reach gh: nothing edits the found PR.
    assertEquals(
      cli.calls.map(_.args.take(3)),
      List(
        Seq("git", "symbolic-ref", "--quiet"),
        Seq("gh", "pr", "create"),
        Seq("gh", "pr", "list")
      )
    )

  test("createPr parses the PR URL returned by gh"):
    val cli = createPrRunner(
      CliResult(0, "https://github.com/acme/widgets/pull/42\n", "")
    )
    val gh = new OsGitHubTool(cli, os.pwd)
    assertEquals(gh.createPr("feat: hi", "hello").orThrow, samplePr)

  test("createPr keeps the host of a GitHub Enterprise PR URL"):
    val cli = createPrRunner(
      CliResult(0, "https://ghe.example.com/acme/widgets/pull/42\n", "")
    )
    val gh = new OsGitHubTool(cli, os.pwd)
    assertEquals(
      gh.createPr("feat: hi", "hello").orThrow,
      prHandle("https://ghe.example.com/acme/widgets/pull/42")
    )

  test("createPr emits a Step event with the opened PR URL"):
    val listener = new CapturingListener
    val cli = createPrRunner(
      CliResult(0, "https://github.com/acme/widgets/pull/42\n", "")
    )
    val gh = new OsGitHubTool(cli, os.pwd, events = listener)
    val _ = gh.createPr("feat: hi", "hello").orThrow
    assertEquals(
      listener.events,
      List(OrcaEvent.Step("Opened PR: https://github.com/acme/widgets/pull/42"))
    )

  test("createPr throws when gh output does not contain a PR URL"):
    val gh =
      new OsGitHubTool(createPrRunner(CliResult(0, "no url here", "")), os.pwd)
    val _ = intercept[OrcaFlowException](gh.createPr("t", "b"))

  test(
    "createPr returns Left(PrAlreadyExists) when gh reports a duplicate and no open PR is found"
  ):
    // git symbolic-ref gives the branch name; gh pr create reports duplicate;
    // gh pr list returns empty → fallback Left(PrAlreadyExists).
    val cli = createPrRunner(
      CliResult(1, "", "a pull request for branch 'feat' already exists"),
      CliResult(0, "[]", "") // gh pr list — no open PR
    )
    val gh = new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate)
    assert(gh.createPr("t", "b").left.exists(_.isInstanceOf[PrAlreadyExists]))

  test(
    "createPr returns Left(NoCommitsToPr) when the pushed branch has no commits vs base"
  ):
    val gh = new OsGitHubTool(
      createPrRunner(
        CliResult(
          1,
          "",
          "pull request create failed: No commits between main and feat"
        )
      ),
      os.pwd
    )
    assert(gh.createPr("t", "b").left.exists(_.isInstanceOf[NoCommitsToPr]))

  test(
    "createPr returns Left(BranchNotPushed) — not NoCommitsToPr — when the head branch is missing remotely"
  ):
    // GitHub's validation error for an unpushed --head branch also contains
    // "no commits"; it must classify as the missing branch, not an empty diff.
    val gh = new OsGitHubTool(
      createPrRunner(
        CliResult(
          1,
          "",
          "GraphQL: Head sha can't be blank, No commits between main and feat, " +
            "Head ref must be a branch (createPullRequest)"
        )
      ),
      os.pwd
    )
    assert(gh.createPr("t", "b").left.exists(_.isInstanceOf[BranchNotPushed]))

  test("createPr throws when not on a branch (detached HEAD)"):
    // `symbolic-ref --quiet` exits 1, printing nothing, when HEAD is detached.
    val cli = new SequencedCliRunner(List(CliResult(1, "", "")))
    val gh = new OsGitHubTool(cli, os.pwd)
    val e = intercept[OrcaFlowException](gh.createPr("t", "b"))
    assert(e.getMessage.contains("not on a branch"), e.getMessage)

  test("readPrComments maps gh api JSON into Comment values"):
    val json =
      """[{"body":"looks good","user":{"login":"alice"}},
        | {"body":"ship it","user":{"login":"bob"}}]""".stripMargin
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(
      gh.readPrComments(samplePr),
      List(Comment("alice", "looks good"), Comment("bob", "ship it"))
    )

  test("readIssue parses title, body, author, and state"):
    val json =
      """{"title":"Crash on save","body":"Steps:\n1. open\n2. save",
        | "user":{"login":"reporter"},"state":"open"}""".stripMargin
    val (cli, gh) = stubGh(CliResult(0, json, ""))
    val issue = gh.readIssue(IssueHandle("acme", "widgets", 7))
    assertEquals(
      issue,
      Issue(
        title = "Crash on save",
        body = "Steps:\n1. open\n2. save",
        author = "reporter",
        state = "open"
      )
    )
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(args.containsSlice(Seq("api", "repos/acme/widgets/issues/7")))

  test("readIssue treats a missing body as empty string"):
    val json =
      """{"title":"No body","body":null,"user":{"login":"a"},"state":"open"}"""
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(gh.readIssue(IssueHandle("a", "b", 1)).body, "")

  test("readIssueComments hits the issues/{n}/comments endpoint"):
    val json = """[{"body":"+1","user":{"login":"u"}}]"""
    val (cli, gh) = stubGh(CliResult(0, json, ""))
    val comments = gh.readIssueComments(IssueHandle("acme", "widgets", 7))
    assertEquals(comments, List(Comment("u", "+1")))
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(
      args.containsSlice(
        Seq("api", "--paginate", "repos/acme/widgets/issues/7/comments")
      )
    )

  test("updatePr patches the PR via the REST API with the new title and body"):
    val (cli, gh) = stubGh(CliResult(0, "", ""))
    gh.updatePr(samplePr, "Fix overflow", "full description")
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assertEquals(args.take(2), List("gh", "api"))
    assert(args.containsSlice(Seq("-X", "PATCH")))
    assert(args.contains("repos/acme/widgets/pulls/42"))
    assert(args.containsSlice(Seq("-f", "title=Fix overflow")))
    assert(args.containsSlice(Seq("-f", "body=full description")))

  test("a gh api call on an issue names no host, leaving that to gh"):
    // An issue ref carries no host, so gh must resolve it (GH_HOST, else the
    // authenticated host) rather than orca pinning it to github.com.
    val json =
      """{"title":"t","body":"b","user":{"login":"a"},"state":"open"}"""
    val (cli, gh) = stubGh(CliResult(0, json, ""))
    val _ = gh.readIssue(IssueHandle("acme", "widgets", 7))
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(!args.contains("--hostname"), args)

  test("a gh api read on a PR handle targets the PR's host"):
    // The read legs pass the host at their own call sites, so they are pinned
    // separately from the mutating ones below.
    val (cli, gh) = stubGh(CliResult(0, "[]", ""))
    val _ =
      gh.readPrComments(
        prHandle("https://ghe.example.com/acme/widgets/pull/42")
      )
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(
      args.containsSlice(Seq("api", "--hostname", "ghe.example.com")),
      args
    )

  test("a gh api call on a PR handle targets the PR's host"):
    val (cli, gh) = stubGh(CliResult(0, "", ""))
    gh.updatePr(
      prHandle("https://ghe.example.com/acme/widgets/pull/42"),
      "Fix overflow",
      "full description"
    )
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(
      args.containsSlice(Seq("api", "--hostname", "ghe.example.com")),
      args
    )

  test("writeComment invokes gh pr comment with the body"):
    val (cli, gh) = stubGh(CliResult(0, "", ""))
    gh.writeComment(samplePr, "nit: whitespace")
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(args.containsSlice(Seq("gh", "pr", "comment", "42")))
    assert(args.containsSlice(Seq("--body", "nit: whitespace")))

  test("a --repo call on a PR handle names the host as HOST/OWNER/REPO"):
    val (cli, gh) = stubGh(CliResult(0, "", ""))
    gh.writeComment(
      prHandle("https://ghe.example.com/acme/widgets/pull/42"),
      "nit: whitespace"
    )
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(
      args.containsSlice(Seq("--repo", "ghe.example.com/acme/widgets")),
      args
    )

  test(
    "writeComment(IssueHandle, body) invokes gh issue comment with the body"
  ):
    val (cli, gh) = stubGh(CliResult(0, "", ""))
    gh.writeComment(IssueHandle("acme", "widgets", 7), "follow-up question")
    val args = cli.lastCall.getOrElse(fail("expected a call")).args
    assert(args.containsSlice(Seq("gh", "issue", "comment", "7")))
    assert(args.containsSlice(Seq("--repo", "acme/widgets")))
    assert(args.containsSlice(Seq("--body", "follow-up question")))

  test("buildStatus reports Success when all checks completed successfully"):
    val json =
      """{"statusCheckRollup":[
        | {"status":"COMPLETED","conclusion":"SUCCESS","name":"test"},
        | {"status":"COMPLETED","conclusion":"SUCCESS","name":"lint"}]}""".stripMargin
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(gh.buildStatus(samplePr).outcome, BuildOutcome.Success)

  test("buildStatus reports Failure when any check failed"):
    val json =
      """{"statusCheckRollup":[
        | {"status":"COMPLETED","conclusion":"SUCCESS","name":"test"},
        | {"status":"COMPLETED","conclusion":"FAILURE","name":"lint"}]}""".stripMargin
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(gh.buildStatus(samplePr).outcome, BuildOutcome.Failure)

  test("buildStatus reports Pending while any check is still running"):
    val json =
      """{"statusCheckRollup":[
        | {"status":"IN_PROGRESS","name":"test"}]}""".stripMargin
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(gh.buildStatus(samplePr).outcome, BuildOutcome.Pending)

  test(
    "buildStatus reports Pending when a still-running check is mixed with an already-failed one"
  ):
    // aggregateOutcome checks `states.contains(CheckState.Pending)` before
    // asking whether any check failed, so one lagging check short-circuits the
    // whole rollup to Pending even when a sibling already resolved to Failure —
    // this keeps waitForBuild polling while other checks run rather than
    // returning Failure the instant the first one lands.
    val json =
      """{"statusCheckRollup":[
        | {"status":"IN_PROGRESS","name":"slow-check"},
        | {"status":"COMPLETED","conclusion":"FAILURE","name":"lint"}]}""".stripMargin
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(gh.buildStatus(samplePr).outcome, BuildOutcome.Pending)

  test(
    "buildStatus reports Pending on an empty check list (CI not registered yet)"
  ):
    // Closes the race where waitForBuild would return Success on the first
    // poll after a push, before GitHub had registered the workflow run.
    val (_, gh) = stubGh(CliResult(0, """{"statusCheckRollup":[]}""", ""))
    assertEquals(gh.buildStatus(samplePr).outcome, BuildOutcome.Pending)

  test("stateOf maps a legacy EXPECTED status context to Pending"):
    // GitHub's legacy commit-status/GraphQL StatusState `EXPECTED` means "a
    // required external CI context registered but hasn't reported yet" —
    // distinct from PENDING (running), but equally not-yet-resolved. Without
    // this classification such a check falls through to an instant Failure,
    // defeating waitForBuild's noChecksGrace machinery.
    assertEquals(
      OsGitHubTool.stateOf(GhCheck(state = Some("EXPECTED"))),
      CheckState.Pending
    )

  test(
    "buildStatus reports Pending for a legacy EXPECTED status context (not yet reporting)"
  ):
    val json =
      """{"statusCheckRollup":[{"state":"EXPECTED","name":"external-ci"}]}"""
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(gh.buildStatus(samplePr).outcome, BuildOutcome.Pending)

  test("stateOf maps an unrecognised conclusion to Unknown(raw)"):
    // A conclusion value this code doesn't know about (e.g. one GitHub adds
    // later) must not silently read as a confirmed CI failure.
    OsGitHubTool.stateOf(
      GhCheck(status = Some("COMPLETED"), conclusion = Some("SOMETHING_NEW"))
    ) match
      case CheckState.Unknown(raw) => assert(raw.contains("SOMETHING_NEW"), raw)
      case other                   => fail(s"expected Unknown, got $other")

  test(
    "buildStatus logs an unrecognised check shape as unknown instead of a bare tag"
  ):
    val json =
      """{"statusCheckRollup":[
        | {"status":"COMPLETED","conclusion":"SOMETHING_NEW","name":"weird"}]}""".stripMargin
    val (_, gh) = stubGh(CliResult(0, json, ""))
    val status = gh.buildStatus(samplePr)
    // Still folds to Failure at the BuildOutcome level (no fourth case there),
    // but the log line names it as unrecognised rather than as a confirmed
    // failure conclusion.
    assertEquals(status.outcome, BuildOutcome.Failure)
    assert(status.log.contains("unknown"), status.log)

  test("buildStatus.checkCount reflects the rollup size directly"):
    // `checkCount` is a structured fact taken straight from
    // `statusCheckRollup.size`, not re-derived from the rendered `log`.
    val (_, emptyGh) = stubGh(CliResult(0, """{"statusCheckRollup":[]}""", ""))
    assertEquals(emptyGh.buildStatus(samplePr).checkCount, 0)

    val json =
      """{"statusCheckRollup":[
        | {"status":"COMPLETED","conclusion":"SUCCESS","name":"test"},
        | {"status":"COMPLETED","conclusion":"SUCCESS","name":"lint"}]}""".stripMargin
    val (_, gh) = stubGh(CliResult(0, json, ""))
    assertEquals(gh.buildStatus(samplePr).checkCount, 2)

  test("waitForBuild polls until the build finishes"):
    val pendingJson =
      """{"statusCheckRollup":[{"status":"IN_PROGRESS","name":"t"}]}"""
    val successJson =
      """{"statusCheckRollup":[{"status":"COMPLETED","conclusion":"SUCCESS","name":"t"}]}"""
    val cli = new StubCliRunner(CliResult(0, pendingJson, ""))
    val gh = new OsGitHubTool(cli, os.pwd, pollInterval = 10.millis)

    // Flip the stub to success after a couple of polls.
    val watcher = new Thread(() =>
      Thread.sleep(30)
      cli.setResponse(CliResult(0, successJson, ""))
    )
    watcher.start()
    val status = gh.waitForBuild(samplePr, timeout = 5.seconds).orThrow
    watcher.join()
    assertEquals(status.outcome, BuildOutcome.Success)

  test("readIssue retries a transient gh failure then succeeds"):
    val issueJson =
      """{"title":"t","body":"b","user":{"login":"u"},"state":"open"}"""
    val cli = new SequencedCliRunner(
      List(
        CliResult(1, "", """Post "https://api.github.com/graphql": EOF"""),
        CliResult(0, issueJson, "")
      )
    )
    val gh = new OsGitHubTool(
      cli,
      os.pwd,
      readRetry = Schedule.immediate.maxRetries(2)
    )
    assertEquals(gh.readIssue(IssueHandle("a", "b", 1)).title, "t")
    assertEquals(cli.callCount, 2) // one failed attempt, then success

  test("waitForBuild rides out a transient gh failure within one poll"):
    // A dropped GraphQL connection makes `gh` exit non-zero (OrcaFlowException);
    // the per-poll Ox retry should absorb a couple of these and still return the
    // eventual status rather than aborting the whole wait.
    val successJson =
      """{"statusCheckRollup":[{"status":"COMPLETED","conclusion":"SUCCESS","name":"t"}]}"""
    val cli = new SequencedCliRunner(
      List(
        CliResult(1, "", """Post "https://api.github.com/graphql": EOF"""),
        CliResult(1, "", """Post "https://api.github.com/graphql": EOF"""),
        CliResult(0, successJson, "")
      )
    )
    val gh = new OsGitHubTool(
      cli,
      os.pwd,
      pollInterval = 1.milli,
      readRetry = Schedule.immediate.maxRetries(3)
    )
    val status = gh.waitForBuild(samplePr, timeout = 5.seconds).orThrow
    assertEquals(status.outcome, BuildOutcome.Success)
    assertEquals(cli.callCount, 3) // two failed attempts, then success

  test("waitForBuild surfaces a gh failure that outlasts the poll retry"):
    // A persistent failure (bad auth, repo gone) must still abort once the
    // bounded retry is exhausted — it doesn't silently spin until the timeout.
    val cli = new SequencedCliRunner(
      List(CliResult(1, "", "gh: not authenticated"))
    )
    val gh = new OsGitHubTool(
      cli,
      os.pwd,
      pollInterval = 1.milli,
      readRetry = Schedule.immediate.maxRetries(2)
    )
    val ex = intercept[OrcaFlowException](
      gh.waitForBuild(samplePr, timeout = 5.seconds)
    )
    assert(ex.getMessage.contains("not authenticated"), ex.getMessage)
    assertEquals(cli.callCount, 3) // initial attempt + two retries

  test(
    "waitForBuild doesn't fire NoChecksConfigured once a check was seen"
  ):
    // Sticky-watermark check: once the rollup has a check, a later
    // transient empty rollup (API blip / retry) must not trigger the
    // "no CI configured" fast-path. With timeout > grace, the loop falls
    // through to BuildTimedOut instead.
    val pendingJson =
      """{"statusCheckRollup":[{"status":"IN_PROGRESS","name":"t"}]}"""
    val cli = new StubCliRunner(CliResult(0, pendingJson, ""))
    val gh = new OsGitHubTool(cli, os.pwd, pollInterval = 5.millis)
    val watcher = new Thread(() =>
      // Wait past the grace window, then flip to an empty rollup. The
      // sticky `sawAnyCheck` should prevent NoChecksConfigured.
      Thread.sleep(40)
      cli.setResponse(CliResult(0, """{"statusCheckRollup":[]}""", ""))
    )
    watcher.start()
    val result = gh.waitForBuild(
      samplePr,
      timeout = 200.millis,
      noChecksGrace = 20.millis
    )
    watcher.join()
    assert(result.left.exists(_.isInstanceOf[BuildTimedOut]))

  test(
    "waitForBuild's sticky watermark carries the ON transition forward across later polls"
  ):
    // Reverse of the transition above: the rollup starts EMPTY (not yet seen),
    // then gains a check on the next poll. `seen` must flip to true there and
    // *stay* true on every later poll — including after the sequenced stub runs
    // out and repeats its last response — so the NoChecksConfigured fast-path
    // never fires even once the grace deadline passes; the loop falls through
    // to BuildTimedOut at the (later) timeout. Pins the recursive `loop(seen)`
    // threading.
    //
    // Call-count-sequenced rather than a wall-clock race, so it can't
    // false-fail under CI scheduling jitter.
    val pendingJson =
      """{"statusCheckRollup":[{"status":"IN_PROGRESS","name":"t"}]}"""
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, """{"statusCheckRollup":[]}""", ""),
        CliResult(0, pendingJson, "")
      )
    )
    val gh = new OsGitHubTool(cli, os.pwd, pollInterval = 1.millis)
    val result = gh.waitForBuild(
      samplePr,
      timeout = 200.millis,
      noChecksGrace = 100.millis
    )
    assert(result.left.exists(_.isInstanceOf[BuildTimedOut]), result)

  test(
    "waitForBuild returns Left(NoChecksConfigured) when checks never register"
  ):
    // No CI configured: every poll comes back with an empty rollup. With
    // noChecksGrace < timeout, returning NoChecksConfigured proves the
    // fast-path fired — it's only reachable via the grace branch.
    val cli =
      new StubCliRunner(CliResult(0, """{"statusCheckRollup":[]}""", ""))
    val gh = new OsGitHubTool(cli, os.pwd, pollInterval = 10.millis)
    val result = gh.waitForBuild(
      samplePr,
      timeout = 5.seconds,
      noChecksGrace = 50.millis
    )
    assert(result.left.exists(_.isInstanceOf[NoChecksConfigured]))

  test("waitForBuild returns Left(BuildTimedOut) when the deadline elapses"):
    val pendingJson =
      """{"statusCheckRollup":[{"status":"IN_PROGRESS","name":"t"}]}"""
    val (_, gh) = stubGh(CliResult(0, pendingJson, ""))
    assert(
      gh.waitForBuild(samplePr, timeout = 30.millis)
        .left
        .exists(_.isInstanceOf[BuildTimedOut])
    )

  // ── createPr idempotency ──────────────────────────────────────────────────

  test(
    "createPr returns Right(existing PR) and emits 'Reusing existing PR' when gh reports 'already exists'"
  ):
    // Call 1: git symbolic-ref to get the current branch name
    // Call 2: gh pr create exits 1 with "already exists"
    // Call 3: gh pr list returns JSON with the existing PR
    val prListJson =
      """[{"number":42,"url":"https://github.com/acme/widgets/pull/42"}]"""
    val listener = new CapturingListener
    val cli = createPrRunner(
      CliResult(1, "", "a pull request for branch 'feat' already exists"),
      CliResult(0, prListJson, "") // gh pr list
    )
    val gh = new OsGitHubTool(
      cli,
      os.pwd,
      events = listener,
      readRetry = Schedule.immediate
    )
    val pr = gh.createPr("feat: hi", "hello").orThrow
    assertEquals(pr, samplePr)
    val callArgs = cli.calls.map(_.args)
    assert(
      callArgs.exists(a =>
        a.containsSlice(
          Seq("gh", "pr", "list", "--head", "feat", "--state", "open")
        )
      ),
      s"expected gh pr list --head feat --state open in calls but got: $callArgs"
    )
    assert(
      listener.events.exists:
        case OrcaEvent.Step(msg) => msg.contains("Reusing existing PR")
        case _                   => false
    )

  test("createPr keeps the host when reusing an existing GitHub Enterprise PR"):
    val prListJson =
      """[{"number":42,"url":"https://ghe.example.com/acme/widgets/pull/42"}]"""
    val cli = createPrRunner(
      CliResult(1, "", "a pull request for branch 'feat' already exists"),
      CliResult(0, prListJson, "")
    )
    val gh = new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate)
    assertEquals(
      gh.createPr("feat: hi", "hello").orThrow,
      prHandle("https://ghe.example.com/acme/widgets/pull/42")
    )

  test("the --head symbolic-ref carries OsGitTool.nonInteractiveEnv"):
    // The git symbolic-ref resolving --head must carry the same non-interactive
    // env as every other git invocation — otherwise a stalled
    // credential/passphrase prompt could hang the flow.
    val cli = createPrRunner(
      CliResult(0, "https://github.com/acme/widgets/pull/42\n", "")
    )
    val gh = new OsGitHubTool(cli, os.pwd)
    val _ = gh.createPr("feat: hi", "hello").orThrow
    val symbolicRefCall =
      cli.calls.headOption.getOrElse(fail("expected a git symbolic-ref call"))
    assertEquals(symbolicRefCall.env.get("GIT_TERMINAL_PROMPT"), Some("0"))
    assert(
      symbolicRefCall.env
        .getOrElse("GIT_SSH_COMMAND", "")
        .contains("-o BatchMode=yes"),
      symbolicRefCall.env.toString
    )

  // ── upsertComment ────────────────────────────────────────────────────────

  test(
    "upsertComment on PrHandle creates a new comment (with marker) when no comment matches"
  ):
    val commentsJson =
      """[{"id":1,"body":"unrelated","user":{"login":"alice"}}]"""
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, commentsJson, ""), // fetchIdentifiedComments
        CliResult(0, "", "") // writeComment create
      )
    )
    val gh = new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate)
    gh.upsertComment(samplePr, "<!-- orca:abc:reject -->", "Rejected.")
    // The create call must embed the marker in the body
    val createCall = cli.calls.last
    assert(createCall.args.containsSlice(Seq("gh", "pr", "comment")))
    val markedBody = "Rejected.\n\n<!-- orca:abc:reject -->"
    assert(createCall.args.contains(markedBody))

  test(
    "upsertComment on PrHandle updates existing comment via PATCH when marker found"
  ):
    val commentsJson =
      """[{"id":99,"body":"Old text\n\n<!-- orca:abc:reject -->","user":{"login":"alice"}}]"""
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, commentsJson, ""), // fetchIdentifiedComments
        CliResult(0, "", "") // PATCH update
      )
    )
    val gh = new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate)
    gh.upsertComment(samplePr, "<!-- orca:abc:reject -->", "New text.")
    // Exactly fetch + PATCH = 2 calls; no comment-create was made
    assertEquals(cli.callCount, 2, "expected exactly fetch + PATCH, not more")
    assert(
      cli.calls.forall(!_.args.containsSlice(Seq("gh", "pr", "comment"))),
      "no comment-create call must be made on the PATCH path"
    )
    val patchCall = cli.calls.last
    assertEquals(patchCall.args.take(2), List("gh", "api"))
    assert(patchCall.args.containsSlice(Seq("-X", "PATCH")))
    // The path must include the comment id 99
    assert(patchCall.args.exists(_.contains("/comments/99")))
    // The body must include both the new text and the marker
    val markedBody = "body=New text.\n\n<!-- orca:abc:reject -->"
    assert(patchCall.args.contains(markedBody))

  test(
    "upsertComment on IssueHandle creates a new comment (with marker) when no comment matches"
  ):
    val commentsJson =
      """[{"id":1,"body":"unrelated","user":{"login":"alice"}}]"""
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, commentsJson, ""), // fetchIdentifiedComments
        CliResult(0, "", "") // writeComment create
      )
    )
    val gh = new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate)
    val issue = IssueHandle("acme", "widgets", 7)
    gh.upsertComment(issue, "<!-- orca:abc:triage -->", "Not a bug.")
    val createCall = cli.calls.last
    assert(createCall.args.containsSlice(Seq("gh", "issue", "comment")))
    val markedBody = "Not a bug.\n\n<!-- orca:abc:triage -->"
    assert(createCall.args.contains(markedBody))

  test(
    "upsertComment on IssueHandle updates existing comment via PATCH when marker found"
  ):
    val commentsJson =
      """[{"id":77,"body":"Old.\n\n<!-- orca:abc:triage -->","user":{"login":"alice"}}]"""
    val cli = new SequencedCliRunner(
      List(
        CliResult(0, commentsJson, ""), // fetchIdentifiedComments
        CliResult(0, "", "") // PATCH update
      )
    )
    val gh = new OsGitHubTool(cli, os.pwd, readRetry = Schedule.immediate)
    val issue = IssueHandle("acme", "widgets", 7)
    gh.upsertComment(issue, "<!-- orca:abc:triage -->", "Updated.")
    // Exactly fetch + PATCH = 2 calls; no comment-create was made
    assertEquals(cli.callCount, 2, "expected exactly fetch + PATCH, not more")
    assert(
      cli.calls.forall(!_.args.containsSlice(Seq("gh", "issue", "comment"))),
      "no comment-create call must be made on the PATCH path"
    )
    val patchCall = cli.calls.last
    assert(patchCall.args.containsSlice(Seq("gh", "api", "-X", "PATCH")))
    assert(patchCall.args.exists(_.contains("/comments/77")))
