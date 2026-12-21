package com.phasmidsoftware.visitor.core

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/**
  * The one [[VisitedSet]] implementation: immutable from the outside, a shared mutable store of
  * ''generation stamps'' underneath (#71, #72).
  *
  * Every version descended from one empty set shares a [[StampLine]], which records for each
  * visited node the generation in which it was visited. A version is just a generation: the number
  * of nodes it has visited. It sees exactly the nodes stamped at or below its generation. A stamp,
  * once written, never changes, so an old version stays the set it was without any rerooting, and
  * `isVisited` is one probe of the line on every version, old or new.
  *
  * Only the newest version stamps in place, since a new stamp must be the next generation. Marking
  * from an older version — using one value twice, which no traversal does — branches: it copies
  * the stamps that version can see into a new line, at a cost proportional to the line.
  *
  * Reads take no lock; see [[StampLine]] for why that is safe. Marking takes the line's lock.
  *
  * Two sets are equal when they have visited the same node keys, as they were when this was a
  * case class over an immutable `Set`, so a [[Traversed]] still compares by content. Equality,
  * `hashCode` and `toString` cost time proportional to the line, not to the version.
  *
  * @param generation the newest stamp this version can see
  * @param line       the stamps, shared with every version on the same line
  * @tparam V the element type
  */
private[core] final class StampedVisitedSet[V] private(generation: Int, line: StampLine[V]) extends VisitedSet[V]:

  def isVisited(v: V): Boolean =
    val s = line.stampOf(v)
    s != 0 && s <= generation

  def markVisited(v: V): VisitedSet[V] =
    if isVisited(v) then this
    else line.synchronized {
      val next = generation + 1
      val l = if line.latest == generation then line else line.branch(generation)
      l.stamp(v, next)
      new StampedVisitedSet(next, l)
    }

  /** The keys of the nodes this version has visited. */
  def keys: Set[Any] = line.keysUpTo(generation)

  override def equals(that: Any): Boolean = that match
    case s: StampedVisitedSet[?] => (s eq this) || keys == s.keys
    case _ => false

  override def hashCode: Int = keys.hashCode

  override def toString: String = keys.mkString("VisitedSet(", ", ", ")")

private[core] object StampedVisitedSet:

  /** An empty set: an array of stamps for a [[DenseNodeIdentity]], a hash map otherwise. */
  def empty[V](identity: NodeIdentity[V]): VisitedSet[V] = new StampedVisitedSet(0, StampLine(identity))

  /** A set holding exactly `nodes`, all stamped as the first generation: one pass, one version. */
  def of[V](identity: NodeIdentity[V], nodes: Iterable[V]): VisitedSet[V] =
    val line = StampLine(identity)
    if nodes.isEmpty then new StampedVisitedSet(0, line)
    else
      nodes.foreach(line.stamp(_, 1))
      new StampedVisitedSet(1, line)

/**
  * The stamps shared by a line of [[StampedVisitedSet]] versions: for each visited node, the
  * generation in which it was visited, and `0` for a node never visited.
  *
  * Writes — [[stamp]] and [[branch]] — are made under the line's lock. Reads are not, and need not
  * be: a version reads only stamps at or below its own generation, which were written before the
  * version existed and never change. A read racing a write sees either the new stamp or none, and
  * the new stamp is newer than any version but the one being made, so either answer is right.
  *
  * @tparam V the element type
  */
private[core] sealed abstract class StampLine[V]:

  /** The newest generation stamped. Read and written under the line's lock. */
  var latest: Int = 0

  /** The stamp of `v`'s node, or `0` if it has none. */
  def stampOf(v: V): Int

  /** Stamp `v`'s node with generation `g`, which becomes [[latest]]. */
  def stamp(v: V, g: Int): Unit

  /** A new line holding just the stamps at or below `g`, with `g` as its latest. */
  def branch(g: Int): StampLine[V]

  /** The keys of the nodes stamped at or below `g`. */
  def keysUpTo(g: Int): Set[Any]

private[core] object StampLine:
  def apply[V](identity: NodeIdentity[V]): StampLine[V] = identity match
    case d: DenseNodeIdentity[V] @unchecked => DenseStampLine(d, new Array[Int](16))
    case _ => HashStampLine(identity, new ConcurrentHashMap[Any, Integer]())

/**
  * Stamps in an array indexed by node number (#72), grown by doubling. The array is replaced, never
  * resized in place, and published through a volatile field, so a reader sees either the old array,
  * which holds every stamp older than the replacement, or the new one, fully copied.
  */
private[core] final class DenseStampLine[V](identity: DenseNodeIdentity[V], initial: Array[Int]) extends StampLine[V]:

  @volatile private var stamps: Array[Int] = initial

  def stampOf(v: V): Int =
    val n = identity.number(v)
    val a = stamps
    if n < a.length then a(n) else 0

  def stamp(v: V, g: Int): Unit =
    val n = identity.number(v)
    var a = stamps
    if n >= a.length then
      val bigger = new Array[Int](math.max(n + 1, a.length * 2))
      System.arraycopy(a, 0, bigger, 0, a.length)
      a = bigger
    a(n) = g
    stamps = a
    latest = g

  def branch(g: Int): StampLine[V] =
    val line = DenseStampLine(identity, stamps.map(s => if s <= g then s else 0))
    line.latest = g
    line

  def keysUpTo(g: Int): Set[Any] =
    val a = stamps
    a.indices.iterator.filter(i => a(i) != 0 && a(i) <= g).toSet

/**
  * Stamps in a hash map from node key (#71). A `ConcurrentHashMap`, so that reads without the lock
  * are safe while another thread writes. A node's key must not be `null`.
  */
private[core] final class HashStampLine[V](identity: NodeIdentity[V], stamps: ConcurrentHashMap[Any, Integer]) extends StampLine[V]:

  def stampOf(v: V): Int =
    val s = stamps.get(identity.key(v))
    if s eq null then 0 else s.intValue

  def stamp(v: V, g: Int): Unit =
    stamps.put(identity.key(v), g): Unit
    latest = g

  def branch(g: Int): StampLine[V] =
    val copy = new ConcurrentHashMap[Any, Integer]()
    stamps.forEach((k, s) => if s.intValue <= g then copy.put(k, s): Unit)
    val line = HashStampLine(identity, copy)
    line.latest = g
    line

  def keysUpTo(g: Int): Set[Any] =
    stamps.asScala.iterator.collect { case (k, s) if s.intValue <= g => k }.toSet
