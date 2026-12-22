package orca.review

import orca.effect.Random

/** What sets one review apart from every other of its run: the prefix of each
  * finding id it mints. Random rather than counted, so a resumed attempt can't
  * reuse a prefix an earlier attempt showed, whatever state survived it.
  */
private[review] opaque type LoopTag = String

private[review] object LoopTag:
  // A UUID's first group, 32 random bits. Short because agents copy the tag into
  // their replies; two of a run's 1000 reviews share one with odds of about 1 in
  // 10,000.
  private val Length: Int = 8

  def fresh()(using random: Random): LoopTag = random.uuid().take(Length)

  def apply(s: String): LoopTag = s

  extension (tag: LoopTag) def value: String = tag

/** Round `number` (1-based) of the review tagged `loop`. */
private[review] case class ReviewRound(loop: LoopTag, number: Int)
