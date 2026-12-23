package orca.settings

import orca.StackSettings

/** The closed set of settings-file keys; `raw` is the exact on-disk spelling
  * (keys are case-sensitive). Split into [[StackKey]], [[CleanupKey]] and
  * [[AgentKey]] so each family's handling matches exhaustively over its own
  * cases — a key added without matching code fails to compile rather than
  * silently falling through.
  */
private[settings] sealed trait SettingKey:
  def raw: String

/** The stack-command keys: project-only, values append in file order. */
private[orca] enum StackKey(val raw: String) extends SettingKey:
  case Format extends StackKey("format")
  case Lint extends StackKey("lint")
  case Test extends StackKey("test")

  def commandsIn(settings: StackSettings): List[String] = this match
    case Format => settings.format
    case Lint   => settings.lint
    case Test   => settings.test

  def appendTo(settings: StackSettings, command: StackCommand): StackSettings =
    StackKey.tabulate: key =>
      val commands = key.commandsIn(settings)
      if key == this then commands :+ command.value else commands

private[orca] object StackKey:
  def tabulate(commands: StackKey => List[String]): StackSettings =
    StackSettings(
      format = commands(Format),
      lint = commands(Lint),
      test = commands(Test)
    )

/** Commands run once when an attempt ends: project-only, values append in file
  * order. Not a [[StackKey]]: discovery neither proposes it nor counts it as a
  * configured stack.
  */
private[settings] case object CleanupKey extends SettingKey:
  val raw: String = "cleanup"

/** The agent role keys: valid in both scopes, single-valued. */
private[settings] enum AgentKey(val raw: String) extends SettingKey:
  case PlanningAgent extends AgentKey("planningAgent")
  case CodingAgent extends AgentKey("codingAgent")
  case ReviewAgent extends AgentKey("reviewAgent")

private[settings] object SettingKey:
  val values: List[SettingKey] =
    StackKey.values.toList ++ (CleanupKey :: AgentKey.values.toList)
  def fromRaw(s: String): Option[SettingKey] = values.find(_.raw == s)
