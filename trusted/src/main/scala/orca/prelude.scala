package orca

import language.experimental.captureChecking

import caps.assumeSafe

import java.nio.file.FileSystems
import scala.language.implicitConversions

/** Pure stand-ins for library entry points safe code can't reference, grouped
  * by library. Import with `import orca.prelude.{*, given}`.
  */
@assumeSafe
object prelude:

  // os-lib

  // Imported givens take precedence over os-lib's implicit-scope conversions,
  // which safe code can't reference.
  given Conversion[String, os.PathChunk] = os.PathChunk.StringPathChunk(_)
  given Conversion[os.RelPath, os.PathChunk] = os.PathChunk.RelPathChunk(_)
  given Conversion[os.SubPath, os.PathChunk] = os.PathChunk.SubPathChunk(_)
  val up: os.RelPath = os.up
  val sub: os.SubPath = os.sub

  /** `path` resolved against `base` unless absolute. */
  def resolvePath(path: String, base: os.Path): os.Path = os.Path(path, base)

  /** `path` as a relative path, if it is one. */
  def relPath(path: String): Option[os.RelPath] = parsed(os.RelPath(path))

  /** `path` as a path below a root, if it is one. */
  def subPath(path: String): Option[os.SubPath] = parsed(os.SubPath(path))

  /** `path` as an absolute path, if it is one. */
  def absolutePath(path: String): Option[os.Path] = parsed(os.Path(path))

  private def parsed[P](parse: => P): Option[P] =
    try Some(parse)
    catch case _: IllegalArgumentException => None

  /** A matcher for the JVM's default glob syntax. */
  def globMatcher(glob: String): os.RelPath => Boolean =
    val m = FileSystems.getDefault.getPathMatcher(s"glob:$glob")
    p => m.matches(p.toNIO)

  // Ox

  /** `ox.either`, without its compile-time check against nesting. */
  // Remove, with the exports below, once safe code may reference Ox.
  // Not an export of `ox.either.apply`: `doc` can't resolve its scaladoc's
  // link to `boundary`.
  inline def either[E, A](
      inline body: scala.util.boundary.Label[Either[E, A]] ?=> A
  ): Either[E, A] =
    scala.util.boundary(Right(body))
  export ox.either.{catching, ok, orThrow}

  // The Scala standard library

  /** `scala.util.control.NonFatal`. */
  object NonFatal:
    def unapply(t: Throwable): Option[Throwable] =
      scala.util.control.NonFatal.unapply(t)

  export scala.concurrent.duration.DurationInt

  extension [A](a: A)
    // Not inline: Scala 3.10.1 types an inline argument's proxy without its
    // captures, so `.discard` on a capturing value fails capture checking
    // (scala/scala3#27736).
    def discard: Unit = ()
    inline def pipe[B](inline f: A => B): B = f(a)
    inline def tap(inline f: A => Unit): A =
      f(a)
      a

  // The JDK

  export java.nio.charset.StandardCharsets.UTF_8

  /** `text` encoded as UTF-8. */
  def utf8Bytes(text: String): IArray[Byte] =
    IArray.unsafeFromArray(text.getBytes(UTF_8))

  /** `bytes` decoded as UTF-8, malformed input replaced. */
  def utf8String(bytes: IArray[Byte]): String =
    String(IArray.genericWrapArray(bytes).toArray, UTF_8)

  /** SHA-256 of `bytes`. */
  def sha256(bytes: Array[Byte]): Array[Byte] =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)

  /** MD5 of `bytes`, for keys other tools derive with it. */
  def md5(bytes: Array[Byte]): Array[Byte] =
    java.security.MessageDigest.getInstance("MD5").digest(bytes)

  /** The classpath resource at absolute `path` as UTF-8 text, `None` when there
    * is none. Resources are part of the program, not effects.
    */
  def resourceText(path: String): Option[String] =
    Option(getClass.getResourceAsStream(path)).map: stream =>
      try scala.io.Source.fromInputStream(stream, "UTF-8").mkString
      finally stream.close()
