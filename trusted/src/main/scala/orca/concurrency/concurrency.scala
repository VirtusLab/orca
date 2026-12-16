package orca.concurrency

import language.experimental.captureChecking

import caps.assumeSafe
import ox.{Fork, Ox, OxUnsupervised, ResourceScope, UnsupervisedFork}
import ox.channels.{BufferCapacity, Channel, ChannelClosed, Source}
import ox.flow.Flow
import ox.resilience.{ResultPolicy, RetryConfig}
import ox.scheduling.Schedule

import scala.concurrent.duration.FiniteDuration
import scala.util.NotGiven

// The Ox operations, and the few JVM concurrency primitives, that safe code
// uses. Ox's types (`Ox`, `Fork`, `Channel`, …) and their members need no
// forwarder. Remove the forwarders once safe code may reference Ox.

@assumeSafe
inline def supervised[T](inline body: Ox ?=> T): T = ox.supervised(body)
@assumeSafe
inline def fork[T](inline body: => T)(using Ox): Fork[T] = ox.fork(body)
@assumeSafe
inline def forkDiscard[T](inline body: => T)(using Ox): Unit =
  ox.forkDiscard(body)
@assumeSafe
inline def forkUnsupervised[T](inline body: => T)(using
    OxUnsupervised
): UnsupervisedFork[T] = ox.forkUnsupervised(body)

@assumeSafe
def useInScope[T](acquire: => T)(release: T => Unit)(using
    ResourceScope
): T = ox.useInScope(acquire)(release)

/** A scope for cleanup only, for code without a concurrency scope. */
@assumeSafe
def resourceScope[T](body: ResourceScope ?=> T)(using
    NotGiven[OxUnsupervised]
): T = ox.resourceScope(body)
@assumeSafe
def releaseAfterScope(release: => Unit)(using ResourceScope): Unit =
  ox.releaseAfterScope(release)

@assumeSafe
inline def forever(inline f: Unit): Nothing = ox.forever(f)

/** `body`'s result, or `None` when it doesn't finish within `duration`; `body`
  * is interrupted then.
  */
@assumeSafe
def timeoutOption[T](duration: FiniteDuration)(body: => T): Option[T] =
  ox.timeoutOption(duration)(body)

/** A thread's identity: equal only to the identity of the same thread. */
@assumeSafe
opaque type ThreadIdentity = Thread

@assumeSafe
def currentThread(): ThreadIdentity = Thread.currentThread()

/** Runs `f` over `items`, at most `parallelism` at a time, calling `onResult`
  * on each result as it completes; results are in completion order. The first
  * failure interrupts the rest and is rethrown.
  */
@assumeSafe
def mapParUnordered[A, R](parallelism: Int)(items: Seq[A])(f: A => R)(
    onResult: R => Unit
): List[R] =
  Flow
    .fromIterable(items)
    .mapParUnordered(parallelism)(f)
    .tap(onResult)
    .runToList()

@assumeSafe
def bufferedChannel[T](capacity: Int): Channel[T] =
  Channel.buffered[T](capacity)
@assumeSafe
def bufferedDefaultChannel[T](using BufferCapacity): Channel[T] =
  Channel.bufferedDefault[T]

/** ox's implicit-scope default, which safe code can't reference. */
@assumeSafe
given defaultBufferCapacity: BufferCapacity = BufferCapacity.default

@assumeSafe
def rendezvousChannel[T]: Channel[T] = Channel.rendezvous[T]

/** An actor running `logic` in a fork of the enclosing scope, one call at a
  * time; its mailbox holds `BufferCapacity` calls. The reference captures what
  * `logic` captures.
  */
@assumeSafe
def actor[T](logic: T^)(using Ox, BufferCapacity): ActorRef[T]^{logic} =
  // Drop `unsafeAssumePure` once Ox is capture-checked (softwaremill/ox#469).
  ActorRef(ox.channels.Actor.create[T](caps.unsafe.unsafeAssumePure(logic)))

/** A reference to an [[actor]]. Calls run on the actor's thread in the order
  * they are sent. A call sees the logic with the reference's captures, so
  * nothing it returns hides them.
  */
@assumeSafe
final class ActorRef[+T] private[concurrency] (
    underlying: ox.channels.ActorRef[T]
):
  /** Runs `f` on the actor and returns its result; a non-fatal throw is
    * rethrown here.
    */
  def ask[U](f: T^{this} => U): U = underlying.ask(f)

  /** Queues `f` without waiting. A throw from `f` ends the enclosing scope. */
  def tell(f: T^{this} => Unit): Unit = underlying.tell(f)

/** What `source` delivers, read lazily until it is done or errored. Each `next`
  * blocks like `receive`.
  */
@assumeSafe
def receiveUntilClosed[T](source: Source[T]): Iterator[T] =
  Iterator
    .continually(source.receiveOrClosed())
    .takeWhile(!_.isInstanceOf[ChannelClosed])
    .map(_.asInstanceOf[T])

@assumeSafe
def retryConfig[E, T](
    schedule: Schedule,
    policy: ResultPolicy[E, T]
): RetryConfig[E, T] = RetryConfig(schedule, policy)
@assumeSafe
def retryWhen[E, T](isWorthRetrying: E => Boolean): ResultPolicy[E, T] =
  ResultPolicy.retryWhen[E, T](isWorthRetrying)
@assumeSafe
def resultPolicy[E, T](
    isSuccess: T => Boolean,
    isWorthRetrying: E => Boolean
): ResultPolicy[E, T] = ResultPolicy(isSuccess, isWorthRetrying)
@assumeSafe
def exponentialBackoff(first: FiniteDuration): Schedule =
  Schedule.exponentialBackoff(first)
