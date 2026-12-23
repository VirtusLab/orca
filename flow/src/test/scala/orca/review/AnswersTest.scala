package orca.review

class AnswersTest extends munit.FunSuite:
  private val F1 = FindingId("F1")
  private val F2 = FindingId("F2")
  private val F9 = FindingId("F9")

  private val handed: List[IdentifiedFinding] =
    reported(List(finding("leaks a handle"), finding("null check missing")))

  test("the first claim for an id wins"):
    assertEquals(
      Answers
        .resolve(handed, List(F1 -> "first", F1 -> "second"))
        .answered,
      List(handed.head -> "first")
    )

  test("a finding with no claim is unanswered"):
    assertEquals(
      Answers.resolve(handed, List(F2 -> "a claim")).unanswered,
      List(handed.head)
    )

  test("an id not handed out is unknown, listed once when repeated"):
    assertEquals(
      Answers
        .resolve(handed, List(F9 -> "first", F1 -> "a claim", F9 -> "second"))
        .unknownIds,
      List(F9)
    )
