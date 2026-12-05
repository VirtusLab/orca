package orca.effect

import java.io.{ByteArrayOutputStream, StringReader}

class TerminalTest extends munit.FunSuite:

  test("ask shows the question on stderr, reads stdin, keeps stdout clean"):
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val answer = Console.withIn(StringReader("yes\n")):
      Console.withOut(out):
        Console.withErr(err):
          Terminal.ambient.ask("go? ")
    assertEquals(answer, Some("yes"))
    assertEquals(err.toString("UTF-8"), "go? ")
    assertEquals(out.toString("UTF-8"), "")

  test("ask answers None at the end of input"):
    val answer = Console.withIn(StringReader("")):
      Console.withErr(ByteArrayOutputStream()):
        Terminal.ambient.ask("go? ")
    assertEquals(answer, None)
