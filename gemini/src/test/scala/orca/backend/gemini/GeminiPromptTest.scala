package orca.backend.gemini

class GeminiPromptTest extends munit.FunSuite:

  private val max = GeminiPrompt.MaxStdinBytes
  // "é" is 2 UTF-8 bytes, so these prompts are about half as many chars as
  // bytes; the trailing newline `writeLine` appends makes up the last byte.
  private val twoByteChars = "é" * ((max - 2) / 2)

  test("a prompt of exactly the stdin limit, newline included, is accepted"):
    assert(GeminiPrompt(twoByteChars + "x").isRight)

  test("a prompt one byte over the stdin limit is rejected with its size"):
    assertEquals(
      GeminiPrompt(twoByteChars + "é"),
      Left(GeminiPrompt.TooLarge(actualBytes = max + 1, limitBytes = max))
    )
