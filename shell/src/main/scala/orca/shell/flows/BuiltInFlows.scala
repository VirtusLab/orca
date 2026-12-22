package orca.shell.flows

import orca.prelude.{UTF_8, sha256}
import orca.shell.OrcaBuild

/** Bundles the built-in flows (ADR 0021 §7) as jar resources under
  * `/orca/shell/flows/` (see build.sbt's resource generator) and extracts them
  * to a real path on disk so scala-cli can run them. A generated `index`
  * resource (newline-separated filenames) drives the listing, since jar
  * resources aren't listable directly.
  */
private[shell] object BuiltInFlows:
  private val resourcePrefix = "/orca/shell/flows/"

  private val depPin =
    s"""^//> using dep "${scala.util.matching.Regex.quote(
        OrcaBuild.Module
      )}:[^"]+"$$""".r

  /** The bundled flows' filenames, from the generated index resource. Visible
    * to the package so `BuiltInFlowsCompileTest` can register one test per flow
    * without extracting first.
    */
  private[flows] def names: List[String] =
    resourceText("index").linesIterator.filter(_.nonEmpty).toList

  private def resourceText(name: String): String =
    val stream = getClass.getResourceAsStream(resourcePrefix + name)
    try
      new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    finally stream.close()

  /** Extracts the built-in flows to
    * `<cacheHome>/orca/shell/<version>/flows/<content hash>` and returns that
    * directory, complete. Files already there are kept as they are.
    *
    * For a [[OrcaBuild.Snapshot]], each flow's orca `//> using dep` line is
    * replaced with the build's [[OrcaBuild.usingDirectives]] — the same
    * treatment `_seed_lib.sh --local` applies, so built-ins resolve against the
    * locally published build.
    */
  def extracted(cacheHome: os.Path, build: OrcaBuild): os.Path =
    val flows = names.map: name =>
      val text = resourceText(name)
      name -> (build match
        case OrcaBuild.Release(_)  => text
        case OrcaBuild.Snapshot(_) => pinToBuild(text, build))
    extractTo(
      cacheHome / "orca" / "shell" / build.version / "flows",
      flows.toMap
    )

  /** Extracts `flows` (filename to content) to a subdirectory of `parent` named
    * by their hash, and returns it. Safe to call from several processes at
    * once, also while others read the directory.
    *
    * @param write
    *   writes content to a staging file; tests pass one that stops midway.
    */
  private[flows] def extractTo(
      parent: os.Path,
      flows: Map[String, String],
      write: (os.Path, String) => Unit = (file, content) =>
        os.write.over(file, content)
  ): os.Path =
    // The version alone doesn't identify the content: a dynver snapshot's dirty
    // timestamp is minute-granular, so a republish within a minute reuses it.
    val dir = parent / contentHash(flows)
    os.makeDir.all(dir)
    // Only missing files are written, so an extraction killed midway is
    // completed by the next one, and a complete directory is never touched.
    flows
      .filterNot((name, _) => os.isFile(dir / name))
      .foreach((name, content) => writeAtomically(dir / name, content, write))
    dir

  private def contentHash(flows: Map[String, String]): String =
    val content = flows.toList.sorted
      .map((name, text) => s"$name\u0000$text\u0000")
      .mkString
    sha256(content.getBytes(UTF_8)).iterator
      .take(6)
      .map(b => f"${b & 0xff}%02x")
      .mkString

  /** `file` only ever appears with all of `content`. If another process creates
    * it first, it is replaced with the same bytes, which a reader can't notice.
    */
  private def writeAtomically(
      file: os.Path,
      content: String,
      write: (os.Path, String) => Unit
  ): Unit =
    // Staged outside the flows' directory, which holds only complete files.
    val tmp = os.temp(
      dir = file / os.up / os.up,
      prefix = s".${file.last}.",
      deleteOnExit = false
    )
    try
      write(tmp, content)
      os.move(tmp, file, replaceExisting = true, atomicMove = true)
    finally
      val _ = os.remove(tmp)

  /** Replaces the orca `using dep` pin line with `build`'s
    * [[OrcaBuild.usingDirectives]] — `_seed_lib.sh --local`'s sed treatment,
    * replicated here.
    */
  private def pinToBuild(content: String, build: OrcaBuild): String =
    content
      .split("\n", -1)
      .map(line => if depPin.matches(line) then build.usingDirectives else line)
      .mkString("\n")
