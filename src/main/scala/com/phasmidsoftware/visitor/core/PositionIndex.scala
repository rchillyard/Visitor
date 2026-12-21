package com.phasmidsoftware.visitor.core

import scala.collection.mutable

/**
  * The index of a [[HeapStore]]: for each queued node, its position in the heap array.
  *
  * Two implementations, chosen by the queue's identity (#72): a hash map from node keys, which
  * works for any [[NodeIdentity]], and an array indexed by node number, for a
  * [[DenseNodeIdentity]]. The store's undo log is the same for both, so rerooting does not know
  * which it has.
  *
  * The operations on elements are the ones the heap algorithms use on every write, so they take
  * the element and leave the index to find its node however suits it, without boxing a key. The
  * operations on keys are for the log's `PutKey` and `RemoveKey`, which run once per `take`.
  *
  * Positions are `Int`s, with `-1` for a node that is not queued.
  *
  * @tparam T the element type
  */
private[core] sealed trait PositionIndex[T]:

  /** How many nodes are indexed. */
  def size: Int

  /** Where `t`'s node is, or `-1` if it is not queued. */
  def positionOf(t: T): Int

  /** Record that `t`'s node is at position `i`. */
  def place(t: T, i: Int): Unit

  /** Forget `t`'s node. */
  def remove(t: T): Unit

  /** Whether `a` and `b` stand for the same node. */
  def sameNode(a: T, b: T): Boolean

  /** Record that the node with key `k` is at position `i`. */
  def putKey(k: Any, i: Int): Unit

  /** Forget the node with key `k`, returning where it was, or `-1` if it was not indexed. */
  def removeKey(k: Any): Int

private[core] object PositionIndex:
  /** The index for `identity`: an array if it is dense, a hash map otherwise. */
  def apply[T](identity: NodeIdentity[T]): PositionIndex[T] = identity match
    case d: DenseNodeIdentity[T] @unchecked => DensePositionIndex(d)
    case _ => HashPositionIndex(identity)

/** A [[PositionIndex]] for any identity: a hash map from node key to position. */
private[core] final class HashPositionIndex[T](identity: NodeIdentity[T]) extends PositionIndex[T]:

  private val positions = mutable.HashMap.empty[Any, Int]

  def size: Int = positions.size

  def positionOf(t: T): Int = positions.getOrElse(identity.key(t), -1)

  def place(t: T, i: Int): Unit = positions(identity.key(t)) = i

  def remove(t: T): Unit = positions -= identity.key(t)

  def sameNode(a: T, b: T): Boolean = identity.key(a) == identity.key(b)

  def putKey(k: Any, i: Int): Unit = positions(k) = i

  def removeKey(k: Any): Int = positions.remove(k).getOrElse(-1)

/**
  * A [[PositionIndex]] for a dense identity: an array from node number to position, `-1` where
  * the node is not queued, grown by doubling to cover the largest number seen.
  */
private[core] final class DensePositionIndex[T](identity: DenseNodeIdentity[T]) extends PositionIndex[T]:

  private var positions: Array[Int] = Array.fill(16)(-1)
  private var count = 0

  def size: Int = count

  def positionOf(t: T): Int = at(identity.number(t))

  def place(t: T, i: Int): Unit = set(identity.number(t), i)

  def remove(t: T): Unit = clear(identity.number(t)): Unit

  def sameNode(a: T, b: T): Boolean = identity.number(a) == identity.number(b)

  def putKey(k: Any, i: Int): Unit = set(k.asInstanceOf[Int], i)

  def removeKey(k: Any): Int = clear(k.asInstanceOf[Int])

  private def at(n: Int): Int = if n < positions.length then positions(n) else -1

  private def set(n: Int, i: Int): Unit =
    if n >= positions.length then grow(n)
    if positions(n) < 0 then count += 1
    positions(n) = i

  private def clear(n: Int): Int =
    val old = at(n)
    if old >= 0 then
      positions(n) = -1
      count -= 1
    old

  private def grow(n: Int): Unit =
    val bigger = Array.fill(math.max(n + 1, positions.length * 2))(-1)
    System.arraycopy(positions, 0, bigger, 0, positions.length)
    positions = bigger
