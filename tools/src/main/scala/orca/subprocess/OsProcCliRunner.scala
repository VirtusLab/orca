package orca.subprocess

import orca.effect.Processes

/** Runs external commands through the caller's `Processes`. Non-zero exits are
  * returned, not thrown: callers inspect `exitCode` and `stderr`, since
  * non-zero exits from tools like `claude -p` carry actionable information.
  */
object OsProcCliRunner extends CliRunner:

  def run(
      args: Seq[String],
      stdin: String,
      env: Map[String, String],
      cwd: os.Path
  )(using procs: Processes): CliResult =
    procs.call(args, cwd = cwd, env = env, stdin = stdin)

  def spawnPiped(
      args: Seq[String],
      env: Map[String, String],
      cwd: os.Path
  )(using procs: Processes): PipedCliProcess =
    procs.spawnPiped(args, cwd = cwd, env = env)
