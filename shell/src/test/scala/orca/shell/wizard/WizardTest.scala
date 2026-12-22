package orca.shell.wizard

import orca.agents.{BackendTag, Effort}
import orca.settings.{AgentSettings, AgentSpec, SettingsFile, SettingsScope}
import orca.shell.ui.{Choice, ShellUi, UiOutcome}

/** Records the `Choice` lists (in shown order) and `input` prompts it was
  * shown, and replays fixed queues of outcomes for `select`, `input`, and
  * `confirm`. `Wizard.run` calls `select` for a harness prompt, then either
  * `select` (curated model) or `input` (free-text model) per role;
  * `Wizard.repairMalformed` only calls `confirm`.
  */
private class ScriptedUi(
    selectScript: List[UiOutcome[Any]] = Nil,
    inputScript: List[UiOutcome[String]] = Nil,
    confirmScript: List[UiOutcome[Boolean]] = Nil
) extends ShellUi:
  private var pendingSelect = selectScript
  private var pendingInput = inputScript
  private var pendingConfirm = confirmScript
  private var shown: List[List[Choice[Any]]] = Nil
  private var inputs: List[(String, Option[String])] = Nil
  private var firstPromptMarked = false

  def recordedChoices: List[List[Choice[Any]]] = shown

  /** Each `select`'s first row: where the cursor starts. */
  def recordedFirstRows: List[Any] = shown.map(_.head.value)
  def recordedInputs: List[(String, Option[String])] = inputs

  // Printed to stdout on the very first prompt of any kind — lets a test
  // assert the wizard's launch intro (also printed via ShellOutput, so it
  // lands in the same captured stream) came before it.
  private def markFirstPrompt(): Unit =
    if !firstPromptMarked then
      firstPromptMarked = true
      println("<<first prompt>>")

  protected def selectInOrder[A](
      title: String,
      choices: List[Choice[A]]
  ): UiOutcome[A] =
    markFirstPrompt()
    shown = shown :+ choices.asInstanceOf[List[Choice[Any]]]
    val outcome = pendingSelect.head
    pendingSelect = pendingSelect.tail
    outcome.asInstanceOf[UiOutcome[A]]

  def confirm(question: String, default: Boolean): UiOutcome[Boolean] =
    markFirstPrompt()
    val outcome = pendingConfirm.head
    pendingConfirm = pendingConfirm.tail
    outcome

  def input(prompt: String, default: Option[String] = None): UiOutcome[String] =
    markFirstPrompt()
    inputs = inputs :+ (prompt -> default)
    val outcome = pendingInput.head
    pendingInput = pendingInput.tail
    outcome

  def inputMultiline(prompt: String): UiOutcome[String] =
    throw new UnsupportedOperationException(
      "Wizard doesn't prompt for multiline input"
    )

class WizardTest extends munit.FunSuite:

  private val probe: String => Boolean = Set("claude", "gemini").contains

  private def withTempPath(body: os.Path => Unit): Unit =
    val dir = os.temp.dir(prefix = "orca-wizard-test")
    try body(dir / "settings.properties")
    finally os.remove.all(dir)

  private def parse(content: String): AgentSettings =
    SettingsFile.parse(content, SettingsScope.UserGlobal).toOption.get.agents

  // A default no-pin path through every role, for tests that only care about
  // the harness choice: claude/claude/gemini, model steps waved through with
  // "harness default" (curated roles) and blank input (gemini).
  private def defaultRoleScript
      : (List[UiOutcome[Any]], List[UiOutcome[String]]) =
    (
      List(
        UiOutcome.Selected(BackendTag.ClaudeCode),
        UiOutcome.Selected(ModelCatalog.ModelPick.Default),
        UiOutcome.Selected(BackendTag.Codex),
        UiOutcome.Selected(ModelCatalog.ModelPick.Default),
        UiOutcome.Selected(BackendTag.Gemini)
      ),
      List(UiOutcome.Selected(""))
    )

  // --- first run: data ---

  test("first run writes explicit lines for all three roles"):
    withTempPath: path =>
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(selectScript, inputScript)
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val agents = parse(os.read(path))
      assertEquals(
        agents.planning,
        Some(AgentSpec(BackendTag.ClaudeCode, None))
      )
      assertEquals(agents.coding, Some(AgentSpec(BackendTag.Codex, None)))
      assertEquals(agents.review, Some(AgentSpec(BackendTag.Gemini, None)))

  test("a curated pick writes harness:model"):
    withTempPath: path =>
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Curated("fable")),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Curated("opus")),
          UiOutcome.Selected(BackendTag.Gemini)
        ),
        inputScript = List(UiOutcome.Selected(""))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val agents = parse(os.read(path))
      assertEquals(
        agents.planning,
        Some(AgentSpec(BackendTag.ClaudeCode, Some("fable")))
      )
      assertEquals(
        agents.coding,
        Some(AgentSpec(BackendTag.ClaudeCode, Some("opus")))
      )

  test("manual entry writes the typed model"):
    withTempPath: path =>
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Manual),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.Gemini)
        ),
        inputScript = List(
          UiOutcome.Selected("claude-opus-5-6[1m]"),
          UiOutcome.Selected("")
        )
      )
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val agents = parse(os.read(path))
      assertEquals(
        agents.planning,
        Some(AgentSpec(BackendTag.ClaudeCode, Some("claude-opus-5-6[1m]")))
      )

  test("blank free text on an open-ended harness writes the bare harness"):
    withTempPath: path =>
      val ui = ScriptedUi(
        selectScript = List.fill(3)(UiOutcome.Selected(BackendTag.Opencode)),
        inputScript = List.fill(3)(UiOutcome.Selected(""))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val agents = parse(os.read(path))
      assertEquals(agents.planning, Some(AgentSpec(BackendTag.Opencode, None)))
      assertEquals(agents.coding, Some(AgentSpec(BackendTag.Opencode, None)))
      assertEquals(agents.review, Some(AgentSpec(BackendTag.Opencode, None)))

  test("free text with a typed model writes harness:model"):
    withTempPath: path =>
      val ui = ScriptedUi(
        selectScript = List.fill(3)(UiOutcome.Selected(BackendTag.Opencode)),
        inputScript = List(
          UiOutcome.Selected("anthropic/claude-sonnet-5"),
          UiOutcome.Selected(""),
          UiOutcome.Selected("")
        )
      )
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val agents = parse(os.read(path))
      assertEquals(
        agents.planning,
        Some(AgentSpec(BackendTag.Opencode, Some("anthropic/claude-sonnet-5")))
      )

  test("a free-text model with a level the harness rejects is asked again"):
    withTempPath: path =>
      val ui = ScriptedUi(
        selectScript = List.fill(3)(UiOutcome.Selected(BackendTag.Pi)),
        inputScript = List(
          UiOutcome.Selected("sonnet@max"), // pi has no max
          UiOutcome.Selected("sonnet@high"),
          UiOutcome.Selected(""),
          UiOutcome.Selected("")
        )
      )
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val agents = parse(os.read(path))
      assertEquals(agents.planning, AgentSpec.parse("pi:sonnet@high").toOption)

  test(
    "first run starts planning on fable, the role's own default model"
  ):
    withTempPath: path =>
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(selectScript, inputScript)
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      assertEquals(
        ui.recordedFirstRows(1),
        ModelCatalog.ModelPick.Curated("fable")
      )

  // --- first run: UI shape ---

  test(
    "first run shows choices in BackendTag order for every role's harness prompt"
  ):
    withTempPath: path =>
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(selectScript, inputScript)
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      // harness prompts are the 1st, 3rd and 5th select calls (claude/codex are
      // curated, so each is followed by a model select before the next role).
      val harnessMenus =
        List(0, 2, 4).map(ui.recordedChoices).map(_.map(_.value))
      val expectedOrder =
        List(
          BackendTag.ClaudeCode,
          BackendTag.Codex,
          BackendTag.Opencode,
          BackendTag.Pi,
          BackendTag.Gemini,
          BackendTag.Grok,
          BackendTag.Antigravity
        )
      assertEquals(harnessMenus, List.fill(3)(expectedOrder))

  test("first run starts every role's harness prompt on the detected harness"):
    withTempPath: path =>
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.Gemini),
          UiOutcome.Selected(BackendTag.Gemini),
          UiOutcome.Selected(BackendTag.Gemini)
        ),
        inputScript = List.fill(3)(UiOutcome.Selected(""))
      )
      assert(Wizard(ui, _ == "gemini", path).run(reconfigure = false))
      assertEquals(ui.recordedFirstRows, List.fill(3)(BackendTag.Gemini))

  test("detection decorates harness labels but never disables a choice"):
    withTempPath: path =>
      val ui = ScriptedUi(selectScript =
        List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        )
      )
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val firstMenu = ui.recordedChoices.head
      assert(
        firstMenu.forall(_.isEnabled),
        "detection must never disable a choice"
      )
      val byTag = firstMenu.map(c => c.value -> c.label).toMap
      assert(
        byTag(BackendTag.ClaudeCode).contains("✓ found"),
        byTag(BackendTag.ClaudeCode)
      )
      assert(
        byTag(BackendTag.Codex).contains("not found on PATH"),
        byTag(BackendTag.Codex)
      )
      assert(
        byTag(BackendTag.Gemini).contains("✓ found"),
        byTag(BackendTag.Gemini)
      )

  test("antigravity is detected by its `agy` binary"):
    withTempPath: path =>
      val ui = ScriptedUi(selectScript =
        List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        )
      )
      val probe: String => Boolean = Set("claude", "agy").contains
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val label = ui.recordedChoices.head
        .collectFirst { case c if c.value == BackendTag.Antigravity => c.label }
        .getOrElse("")
      assert(label.contains("✓ found"), label)

  // --- re-configure: data ---

  test(
    "re-configure starts on the pin's curated row and keeps it when re-chosen"
  ):
    withTempPath: path =>
      os.write(
        path,
        """codingAgent = claude:sonnet
          |planningAgent = claude
          |reviewAgent = gemini
          |""".stripMargin
      )
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode), // planning: unchanged
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(
            BackendTag.ClaudeCode
          ), // coding: re-chosen, keeps :sonnet
          UiOutcome.Selected(ModelCatalog.ModelPick.Curated("sonnet")),
          UiOutcome.Selected(BackendTag.Gemini) // review: unchanged
        ),
        inputScript = List(UiOutcome.Selected(""))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      assertEquals(
        ui.recordedFirstRows(3),
        ModelCatalog.ModelPick.Curated("sonnet")
      )
      val agents = parse(os.read(path))
      assertEquals(
        agents.coding,
        Some(AgentSpec(BackendTag.ClaudeCode, Some("sonnet")))
      )

  test("re-configure drops the model pin when the harness changes"):
    withTempPath: path =>
      os.write(path, "codingAgent = claude:sonnet\n")
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(
            BackendTag.Gemini
          ), // coding: switched away from claude
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        ),
        inputScript = List(UiOutcome.Selected("")) // coding's gemini model
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      val agents = parse(os.read(path))
      assertEquals(agents.coding, Some(AgentSpec(BackendTag.Gemini, None)))

  test("re-configure keeps a hand-written effort on the same harness"):
    withTempPath: path =>
      os.write(path, "codingAgent = claude:sonnet@high\n")
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        )
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      val agents = parse(os.read(path))
      assertEquals(agents.coding.flatMap(_.effort), Some(Effort.High))

  test("re-configure with a typed effort replaces the existing one"):
    withTempPath: path =>
      os.write(path, "planningAgent = pi:sonnet@high\n")
      val ui = ScriptedUi(
        selectScript = List.fill(3)(UiOutcome.Selected(BackendTag.Pi)),
        inputScript = List(
          UiOutcome.Selected("sonnet@low"),
          UiOutcome.Selected(""),
          UiOutcome.Selected("")
        )
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      val agents = parse(os.read(path))
      assertEquals(agents.planning, AgentSpec.parse("pi:sonnet@low").toOption)

  test("re-configure onto harness default clears an existing pin"):
    withTempPath: path =>
      os.write(
        path,
        """codingAgent = claude:sonnet
          |planningAgent = claude
          |reviewAgent = gemini
          |""".stripMargin
      )
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default), // clears :sonnet
          UiOutcome.Selected(BackendTag.Gemini)
        ),
        inputScript = List(UiOutcome.Selected(""))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      val agents = parse(os.read(path))
      assertEquals(agents.coding, Some(AgentSpec(BackendTag.ClaudeCode, None)))

  test(
    "re-configure prefills manual entry with a pin that isn't in the curated list"
  ):
    withTempPath: path =>
      os.write(path, "codingAgent = claude:claude-opus-5-6[1m]\n")
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Manual),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        ),
        inputScript = List(UiOutcome.Selected("claude-opus-5-6[1m]"))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      assertEquals(
        ui.recordedFirstRows(3),
        ModelCatalog.ModelPick.Manual
      )
      assertEquals(
        ui.recordedInputs.head,
        (
          "Coding model (Enter keeps current, - clears)" -> Some(
            "claude-opus-5-6[1m]"
          )
        )
      )
      val agents = parse(os.read(path))
      assertEquals(
        agents.coding,
        Some(AgentSpec(BackendTag.ClaudeCode, Some("claude-opus-5-6[1m]")))
      )

  test(
    "re-configure: re-submitting the same value on an open-ended harness keeps the pin"
  ):
    withTempPath: path =>
      os.write(path, "planningAgent = opencode:anthropic/claude-sonnet-5\n")
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.Opencode), // planning: unchanged
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        ),
        inputScript = List(UiOutcome.Selected("anthropic/claude-sonnet-5"))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      val agents = parse(os.read(path))
      assertEquals(
        agents.planning,
        Some(AgentSpec(BackendTag.Opencode, Some("anthropic/claude-sonnet-5")))
      )

  test(
    "re-configure: submitting '-' clears an open-ended harness's pin"
  ):
    withTempPath: path =>
      os.write(path, "planningAgent = opencode:anthropic/claude-sonnet-5\n")
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.Opencode),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        ),
        inputScript = List(UiOutcome.Selected("-"))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      assert(ui.recordedInputs.head._1.contains("- clears"))
      val agents = parse(os.read(path))
      assertEquals(agents.planning, Some(AgentSpec(BackendTag.Opencode, None)))

  test("re-configure: submitting '-' on the manual entry clears the pin"):
    withTempPath: path =>
      os.write(path, "codingAgent = claude:claude-opus-5-6[1m]\n")
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Manual),
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default)
        ),
        inputScript = List(UiOutcome.Selected("-"))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      val agents = parse(os.read(path))
      assertEquals(agents.coding, Some(AgentSpec(BackendTag.ClaudeCode, None)))

  // --- re-configure: UI shape ---

  test("re-configure marks the current harness's choice as current"):
    withTempPath: path =>
      os.write(
        path,
        """codingAgent = claude:sonnet
          |planningAgent = claude
          |reviewAgent = gemini
          |""".stripMargin
      )
      val ui = ScriptedUi(
        selectScript =
          List(
            UiOutcome.Selected(BackendTag.ClaudeCode),
            UiOutcome.Selected(ModelCatalog.ModelPick.Default),
            UiOutcome.Selected(BackendTag.ClaudeCode),
            UiOutcome.Selected(ModelCatalog.ModelPick.Curated("sonnet")),
            UiOutcome.Selected(BackendTag.Gemini)
          ),
        inputScript = List(UiOutcome.Selected(""))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      // the coding-role harness menu (3rd select overall) marks it "(current)"
      val codingMenu = ui.recordedChoices(2)
      val currentLabel =
        codingMenu.find(_.value == BackendTag.ClaudeCode).get.label
      assert(currentLabel.contains("(current)"), currentLabel)

  test(
    "re-configure starts each harness prompt on the current harness, not the fallback"
  ):
    withTempPath: path =>
      os.write(
        path,
        """codingAgent = gemini
          |planningAgent = claude
          |reviewAgent = gemini
          |""".stripMargin
      )
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.Gemini),
          UiOutcome.Selected(BackendTag.Gemini)
        ),
        inputScript = List(UiOutcome.Selected(""), UiOutcome.Selected(""))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))
      assertEquals(
        List(0, 2, 3).map(ui.recordedFirstRows),
        List(BackendTag.ClaudeCode, BackendTag.Gemini, BackendTag.Gemini)
      )

  test(
    "re-configure preserves unrelated comments and blank lines via the surgical update"
  ):
    withTempPath: path =>
      os.write(path, "# a hand-written note\n\ncodingAgent = codex\n")
      val ui = ScriptedUi(
        selectScript = List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.Codex),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Selected(BackendTag.Gemini)
        ),
        inputScript = List(UiOutcome.Selected(""))
      )
      assert(Wizard(ui, probe, path).run(reconfigure = true))
      assert(os.read(path).startsWith("# a hand-written note\n\n"))

  test(
    "re-configure past a malformed file rewrites it from scratch instead of patching junk through"
  ):
    withTempPath: path =>
      os.write(path, "not a valid line\n")
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(selectScript, inputScript)
      assert(Wizard(ui, probe, path).run(reconfigure = true))

      // The gate: the malformed file is rewritten from scratch — the result
      // parses cleanly and the junk is gone. What the chosen roles serialise to
      // is covered by the first-run data test.
      val written = os.read(path)
      assert(
        SettingsFile.parse(written, SettingsScope.UserGlobal).isRight,
        s"the rewritten file must parse cleanly, got: $written"
      )
      assert(
        !written.contains("not a valid line"),
        s"the malformed junk must not survive, got: $written"
      )

  test(
    "first run over a pre-existing comments-only file preserves comments via the surgical update"
  ):
    withTempPath: path =>
      os.write(path, "# a hand-written note\n\n")
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(selectScript, inputScript)
      assert(Wizard(ui, probe, path).run(reconfigure = false))

      val written = os.read(path)
      assert(written.startsWith("# a hand-written note\n\n"), written)
      val agents = parse(written)
      assertEquals(
        agents.planning,
        Some(AgentSpec(BackendTag.ClaudeCode, None))
      )
      assertEquals(agents.coding, Some(AgentSpec(BackendTag.Codex, None)))
      assertEquals(agents.review, Some(AgentSpec(BackendTag.Gemini, None)))

  // --- cancellation ---

  test("Cancelled on the Planning harness prompt writes nothing"):
    withTempPath: path =>
      val ui = ScriptedUi(selectScript = List(UiOutcome.Cancelled))
      assert(!Wizard(ui, probe, path).run(reconfigure = false))
      assert(!os.exists(path))

  test("Cancelled on a curated model prompt writes nothing"):
    withTempPath: path =>
      val ui = ScriptedUi(selectScript =
        List(UiOutcome.Selected(BackendTag.ClaudeCode), UiOutcome.Cancelled)
      )
      assert(!Wizard(ui, probe, path).run(reconfigure = false))
      assert(!os.exists(path))

  test("Cancelled on a later role's harness prompt writes nothing"):
    withTempPath: path =>
      val ui = ScriptedUi(selectScript =
        List(
          UiOutcome.Selected(BackendTag.ClaudeCode),
          UiOutcome.Selected(ModelCatalog.ModelPick.Default),
          UiOutcome.Cancelled
        )
      )
      assert(!Wizard(ui, probe, path).run(reconfigure = false))
      assert(!os.exists(path))

  test("Cancelled on a free-text model prompt writes nothing"):
    withTempPath: path =>
      val ui = ScriptedUi(
        selectScript = List(UiOutcome.Selected(BackendTag.Gemini)),
        inputScript = List(UiOutcome.Cancelled)
      )
      assert(!Wizard(ui, probe, path).run(reconfigure = false))
      assert(!os.exists(path))

  // --- pure model-selection helpers ---

  test(
    "curated lists CLI-resolved aliases for claude and codex, nothing for open-ended harnesses"
  ):
    assertEquals(ModelCatalog.curated(BackendTag.Opencode), Nil)
    assertEquals(ModelCatalog.curated(BackendTag.Pi), Nil)
    assertEquals(ModelCatalog.curated(BackendTag.Gemini), Nil)
    assertEquals(ModelCatalog.curated(BackendTag.Grok), Nil)
    assertEquals(ModelCatalog.curated(BackendTag.Antigravity), Nil)
    assertEquals(
      ModelCatalog.curated(BackendTag.Codex).map(_._1),
      List("gpt-6.2-sol", "gpt-6.3-astra", "gpt-6-luna")
    )

  test("roleDefault starts only planning on claude off the flagship"):
    assertEquals(
      List(Wizard.Role.Planning, Wizard.Role.Coding, Wizard.Role.Review)
        .map(Wizard.roleDefault(_, BackendTag.ClaudeCode)),
      List(Some("fable"), None, None)
    )

  private val claudeRows = ModelCatalog.curated(BackendTag.ClaudeCode)

  test("defaultPick starts on the pinned model's curated row"):
    assertEquals(
      ModelCatalog.defaultPick(
        claudeRows,
        default = Some("fable"),
        current = Some("sonnet")
      ),
      ModelCatalog.ModelPick.Curated("sonnet")
    )

  test("defaultPick starts on manual entry for a pin outside the curated rows"):
    assertEquals(
      ModelCatalog.defaultPick(
        claudeRows,
        default = Some("fable"),
        current = Some("claude-opus-5-6[1m]")
      ),
      ModelCatalog.ModelPick.Manual
    )

  test("defaultPick starts on the default without a pin"):
    assertEquals(
      ModelCatalog
        .defaultPick(claudeRows, default = Some("fable"), current = None),
      ModelCatalog.ModelPick.Curated("fable")
    )

  test("defaultPick starts on the first curated row without a pin or default"):
    assertEquals(
      ModelCatalog.defaultPick(claudeRows, default = None, current = None),
      ModelCatalog.ModelPick.Curated("opus")
    )

  test(
    "freeTextHint hints at the opencode, pi and antigravity model formats, nothing elsewhere"
  ):
    assert(
      ModelCatalog.freeTextHint(BackendTag.Opencode).contains("provider/model")
    )
    assert(ModelCatalog.freeTextHint(BackendTag.Pi).contains(":thinking"))
    assert(
      ModelCatalog
        .freeTextHint(BackendTag.Antigravity)
        .contains("gemini-4-hydrogen-high")
    )
    assertEquals(ModelCatalog.freeTextHint(BackendTag.Gemini), "")
    assertEquals(ModelCatalog.freeTextHint(BackendTag.Grok), "")

  test(
    "resolveModelInput treats blank or '-' as no pin, anything else as the model"
  ):
    assertEquals(ModelCatalog.resolveModelInput(""), None)
    assertEquals(ModelCatalog.resolveModelInput("   "), None)
    assertEquals(ModelCatalog.resolveModelInput("-"), None)
    assertEquals(ModelCatalog.resolveModelInput(" sonnet "), Some("sonnet"))

  test("clearAffordance only appears when there's a pin to clear"):
    assertEquals(ModelCatalog.clearAffordance(None), "")
    assert(ModelCatalog.clearAffordance(Some("sonnet")).contains("- clears"))

  // --- repairMalformed ---

  test(
    "repairMalformed: accepting runs the wizard and rewrites the file with the chosen roles"
  ):
    withTempPath: path =>
      os.write(path, "not a valid line\n")
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(
        selectScript,
        inputScript,
        confirmScript = List(UiOutcome.Selected(true))
      )
      Wizard(ui, probe, path).repairMalformed()

      assert(
        ui.recordedChoices.nonEmpty,
        "accepting must run the wizard's role prompts"
      )
      val written = os.read(path)
      val agents = parse(written)
      assertEquals(
        agents.planning,
        Some(AgentSpec(BackendTag.ClaudeCode, None))
      )
      assertEquals(agents.coding, Some(AgentSpec(BackendTag.Codex, None)))
      assertEquals(agents.review, Some(AgentSpec(BackendTag.Gemini, None)))
      assert(
        !written.contains("not a valid line"),
        s"the malformed file must be replaced, got: $written"
      )

  test(
    "repairMalformed: declining leaves the file untouched and skips the wizard"
  ):
    withTempPath: path =>
      val original = "not a valid line\n"
      os.write(path, original)
      val ui = ScriptedUi(confirmScript = List(UiOutcome.Selected(false)))
      Wizard(ui, probe, path).repairMalformed()

      assertEquals(os.read(path), original)
      assertEquals(
        ui.recordedChoices,
        Nil,
        "declining must not run the wizard's role prompts"
      )

  test(
    "repairMalformed: cancelling mid-wizard leaves the original malformed content on disk"
  ):
    withTempPath: path =>
      val original = "not a valid line\n"
      os.write(path, original)
      val ui = ScriptedUi(
        selectScript = List(UiOutcome.Cancelled),
        confirmScript = List(UiOutcome.Selected(true))
      )
      Wizard(ui, probe, path).repairMalformed()

      assertEquals(
        os.read(path),
        original,
        "cancelling mid-wizard must not lose the original malformed content"
      )

  // --- launch intro ---

  private def captured(body: => Unit): String =
    val buffer = new java.io.ByteArrayOutputStream()
    Console.withOut(new java.io.PrintStream(buffer))(body)
    buffer.toString

  test("first run prints the launch intro before the first prompt"):
    withTempPath: path =>
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(selectScript, inputScript)
      val output = captured:
        val ok = Wizard(ui, probe, path).run(reconfigure = false)
        assert(ok)

      val introLine =
        output.linesIterator.indexWhere(_.contains("Setting up Orca"))
      val promptLine =
        output.linesIterator.indexWhere(_.contains("<<first prompt>>"))
      assert(introLine >= 0, s"expected an intro line, got:\n$output")
      assert(
        promptLine >= 0,
        s"expected the first-prompt marker, got:\n$output"
      )
      assert(
        introLine < promptLine,
        s"intro must precede the first prompt, got:\n$output"
      )
      assert(
        output.contains(s"Settings will be saved to $path."),
        s"expected the future-tense save line (nothing's saved yet), got:\n$output"
      )

  test("reconfigure does not print the launch intro"):
    withTempPath: path =>
      val (selectScript, inputScript) = defaultRoleScript
      val ui = ScriptedUi(selectScript, inputScript)
      val output = captured:
        val ok = Wizard(ui, probe, path).run(reconfigure = true)
        assert(ok)

      assert(
        !output.contains("Setting up Orca"),
        s"reconfigure must not print the launch intro, got:\n$output"
      )
