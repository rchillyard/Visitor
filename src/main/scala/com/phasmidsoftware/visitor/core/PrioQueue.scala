package com.phasmidsoftware.visitor.core

import scala.annotation.tailrec

// ============================================================
// AbstractPrioQueue — the contract the two queues share
// ============================================================

/**
  * An immutable priority queue abstraction whose elements are retrieved according
  * to the priority ordering defined by a concrete implementation.
  *
  * Adding or removing elements does not mutate the existing queue. Instead,
  * operations return a new queue that reflects the requested change.
  *
  * Implementations determine how priorities are assigned, how elements with equal
  * priority are ordered, and '''whether duplicates are permitted''': [[PrioQueue]]
  * admits them, while [[IndexedPrioQueue]] holds at most one entry per element, which
  * is what makes its index meaningful and its `decreaseKey` correct.
  *
  * `head` and `take` are partial: both require a non-empty queue, and both raise
  * `IllegalArgumentException` otherwise. Guard with [[isEmpty]], as [[Traversal.traverse]]
  * does through [[Frontier]].
  *
  * @tparam T the type of elements stored in the priority queue
  */
trait AbstractPrioQueue[T]:

  /**
    * Adds an element to this priority queue, preserving the queue ordering.
    *
    * Whether a duplicate is stored, ignored or merged is the implementation's business;
    * see the note on duplicates above.
    *
    * @param t the element to add
    * @return a new priority queue incorporating `t`
    */
  def offer(t: T): AbstractPrioQueue[T]

  /**
    * Removes the head element from this priority queue and returns it together
    * with the remaining queue. The original queue is unchanged.
    *
    * @return a tuple containing the removed element and a new priority queue without that element
    * @throws IllegalArgumentException if this queue is empty
    */
  def take: (T, AbstractPrioQueue[T])

  /**
    * Determines whether this priority queue contains no elements.
    *
    * @return `true` if this priority queue has no elements, otherwise `false`
    */
  def isEmpty: Boolean

  /**
    * Returns the number of elements currently contained in this priority queue.
    *
    * @return the number of elements in this priority queue
    */
  def size: Int

  /**
    * Returns the head element of this priority queue without removing it.
    *
    * @return the element with the highest priority according to this queue's ordering
    * @throws IllegalArgumentException if this queue is empty
    */
  def head: T

// ============================================================
// PrioQueue — priority queue ADT, delegates to BinaryHeap
// ============================================================

/**
  * An immutable priority queue ADT backed by [[BinaryHeap]].
  *
  * Duplicates are permitted. The minimum element is dequeued first
  * (or maximum via [[PrioQueue.emptyMax]]).
  *
  * [[Ordering]][T] is captured at construction time so that
  * [[Frontier]][PrioQueue] remains fully polymorphic — no `Ordering`
  * context is needed at `offer` / `take` call sites.
  *
  * For a priority queue that also supports O(log n) `decreaseKey`,
  * see [[IndexedPrioQueue]].
  *
  * @param heap the underlying binary heap
  * @tparam T the element type
  */
case class PrioQueue[T] private(private val heap: BinaryHeap[T]) extends AbstractPrioQueue[T]:

  def offer(t: T): PrioQueue[T] = copy(heap = heap.insert(t))

  def take: (T, PrioQueue[T]) =
    val (min, h) = heap.removeMin
    (min, copy(heap = h))

  def isEmpty: Boolean = heap.isEmpty

  def size: Int = heap.size

  def head: T = heap.head

object PrioQueue:
  /** Min-priority queue — smallest element dequeued first. */
  def empty[T: Ordering]: PrioQueue[T] =
    PrioQueue(BinaryHeap.empty[T])

  /** Max-priority queue — largest element dequeued first. */
  def emptyMax[T: Ordering]: PrioQueue[T] =
    PrioQueue(BinaryHeap.empty[T](using Ordering[T].reverse))

// ============================================================
// IndexedPrioQueue — PrioQueue ADT extended with decreaseKey
// ============================================================

/**
  * An immutable indexed priority queue: one entry per node, O(log n) `offer`, `take` and
  * `decreaseKey`, and O(1) `contains`.
  *
  * ==One entry per node==
  *
  * What counts as the same node is the queue's [[NodeIdentity]], fixed when it is created: with
  * [[NodeIdentity.element]] it is the element itself, and with [[NodeIdentity.bySecond]] a
  * `(cost, vertex)` element's node is its vertex. The queue never holds two entries for one node.
  * Offering an element whose node is already queued replaces that entry if the new element sorts
  * strictly first — a `decreaseKey` — and is a no-op otherwise.
  *
  * That is what a best-first traversal needs from its frontier. It offers every neighbour it
  * generates, improving or not, and until 1.11.0 this queue keyed its index on the whole element,
  * so `(5.0, w)` and `(3.2, w)` were two entries. A weighted traversal therefore queued one entry
  * per ''edge'' rather than per vertex, and spent most of its time taking entries the visited set
  * then discarded (#62).
  *
  * ==Immutable, with a mutable heap inside==
  *
  * Every operation returns a new queue and leaves this one valid, exactly as before. Underneath,
  * since #67, there is one mutable array and one mutable index, shared by every queue descended
  * from the same `empty`, and each queue value is a [[HeapVersion]] of that shared state. The
  * newest version owns the state; an older one holds the writes that would take it back. So a
  * queue used linearly — each value used once and replaced by its successor, as a traversal uses
  * its frontier — gets the speed of a mutable heap, and an old queue value still works, at the
  * cost of replaying the writes made since. See [[HeapVersion]] for the mechanism.
  *
  * Until #67 the heap was a persistent `Vector` and the index an immutable `Map`, so each of the
  * O(log n) positions a sift touched cost a path copy in both. After #62 that was still about
  * half of Gryphon's Dijkstra at 64,000 vertices.
  *
  * Safe to share between threads: each operation takes a lock on the shared state, because
  * bringing an older version up to date writes to it.
  *
  * Minimum element is dequeued first (or maximum via [[IndexedPrioQueue.emptyMax]]).
  *
  * @param version  this queue's view of the shared heap
  * @param identity what makes two elements the same node; the [[VisitedSet]] of a traversal over
  *                 this queue must use the same one, which is why `Traversal.bestFirstWeighted`
  *                 reads it from here
  * @tparam T the element type
  */
final class IndexedPrioQueue[T] private(
                                         private val version: HeapVersion[T],
                                         private[core] val identity: NodeIdentity[T]
                                       ) extends AbstractPrioQueue[T]:

  def isEmpty: Boolean = version.read(_.isEmpty)

  def size: Int = version.read(_.size)

  def head: T = version.read(_.head)

  /** Whether this version's index agrees with its heap array: for tests. */
  private[core] def consistent: Boolean = version.read(_.consistent)

  /**
    * Add an element, keeping one entry per node. O(log n).
    *
    * If `t`'s node is not queued, `t` is inserted. If it is, and `t` sorts strictly before the
    * queued entry, `t` replaces it, exactly as `decreaseKey` would; otherwise this is a no-op,
    * and the queue returned is this one.
    */
  def offer(t: T): IndexedPrioQueue[T] = next(version.advance(_.offer(t))._2)

  /**
    * Remove and return the head element. O(log n).
    *
    * @throws IllegalArgumentException if this queue is empty
    */
  def take: (T, IndexedPrioQueue[T]) =
    val (min, v) = version.advance(_.take())
    (min, next(v))

  /**
    * Replace `oldT` with `newT` if `newT` has strictly lower priority.
    * If `oldT`'s node is not queued, this is a no-op. O(log n).
    *
    * `oldT` is found by its node, so with [[NodeIdentity.bySecond]] any element for the same vertex
    * will do. `newT` may be a different node — with [[NodeIdentity.element]] it necessarily is —
    * but not one that is already queued elsewhere, since the queue would then hold two entries
    * for it; that raises `IllegalArgumentException`. For a traversal, prefer `offer`, which lowers
    * an entry without needing to know what it currently holds.
    *
    * `newT` is written over `oldT` in place and sifted up. Lowering a key can only move an
    * element towards the root, so sifting up alone restores the invariant — which is why the
    * "strictly lower" guard is a precondition rather than merely an optimisation.
    *
    * ==This was O(n log n) until 1.9.1==
    *
    * It removed `oldT` by patching the array, rebuilt the whole heap by folding `insert` over
    * every remaining element, inserted `newT`, then rebuilt the index from the finished array.
    * Measured at 1000 elements, thirty thousand calls took 1.1 s with 250 queued and 4.4 s with
    * 1000: linear in the queue size where it should be logarithmic. See #32, and
    * rchillyard/Gryphon#164 for the measurements that prompted it.
    */
  def decreaseKey(oldT: T, newT: T): IndexedPrioQueue[T] = next(version.advance(_.decreaseKey(oldT, newT))._2)

  /**
    * Returns true if `t`'s node is currently queued. O(1).
    */
  def contains(t: T): Boolean = version.read(_.contains(t))

  override def toString: String = version.read(_.elements.mkString("IndexedPrioQueue(", ", ", ")"))

  /** This queue if the operation changed nothing, otherwise a queue for the version it left. */
  private def next(v: HeapVersion[T]): IndexedPrioQueue[T] =
    if v eq version then this else new IndexedPrioQueue(v, identity)

object IndexedPrioQueue:

  /**
    * Min-priority indexed queue — smallest element dequeued first.
    *
    * There is deliberately no default `NodeIdentity`: say which one you mean, as
    * `given NodeIdentity[W] = NodeIdentity.bySecond` for a weighted traversal or
    * `NodeIdentity.element` otherwise. See [[NodeIdentity]] for why.
    */
  def empty[T: Ordering](using identity: NodeIdentity[T]): IndexedPrioQueue[T] =
    new IndexedPrioQueue(HeapVersion.empty(Ordering[T], identity), identity)

  /** Max-priority indexed queue — largest element dequeued first. See `empty` on identity. */
  def emptyMax[T: Ordering](using identity: NodeIdentity[T]): IndexedPrioQueue[T] =
    new IndexedPrioQueue(HeapVersion.empty(Ordering[T].reverse, identity), identity)

// ============================================================
// BinaryHeap — the pure data structure PrioQueue delegates to
//
// Last in the file because it is the implementation detail, not the interface:
// a reader arriving at PrioQueue.scala wants the queues first.
// ============================================================

/**
  * An immutable binary min-heap: the representation behind [[PrioQueue]].
  *
  * This is a pure data structure: it knows only about the heap array and the
  * two structural operations that maintain the heap invariant (sift-up and
  * sift-down). It has no knowledge of deduplication or priority queue policy;
  * those belong to [[PrioQueue]].
  *
  * It is deliberately NOT an [[AbstractPrioQueue]]. Its `insert` and `removeMin` are
  * the structural operations the queue is built from, not the queue operations
  * themselves; conflating them would make the thing being delegated to look like a
  * sibling of the thing delegating.
  *
  * [[IndexedPrioQueue]] used this too, with each sift reporting the positions it disturbed so that
  * the queue's immutable index could be repaired. Since #67 it has a mutable heap of its own
  * ([[HeapStore]]), which maintains its index as it writes, and that tracking is gone.
  *
  * The heap is 0-indexed: root at index 0, children of node i at 2i+1 and 2i+2.
  * All operations are O(log n) except [[isEmpty]] which is O(1).
  *
  * @param data the heap array
  * @param ord  the ordering used to maintain the heap invariant
  * @tparam T the element type
  */
private[core] case class BinaryHeap[T](data: Vector[T])(using val ord: Ordering[T]):

  def isEmpty: Boolean = data.isEmpty

  def size: Int = data.size

  def head: T =
    require(data.nonEmpty, "head on empty heap")
    data(0)

  /**
    * Insert a new element, restoring the heap invariant by sifting up. O(log n).
    * Duplicate elements are permitted.
    */
  def insert(t: T): BinaryHeap[T] =
    val appended = data :+ t
    copy(data = siftUp(appended, appended.size - 1))

  /**
    * Remove and return the minimum element, restoring the heap invariant by
    * sifting down. O(log n). Requires the heap to be non-empty.
    */
  def removeMin: (T, BinaryHeap[T]) =
    require(data.nonEmpty, "removeMin on empty heap")
    val min = data(0)
    // The size-1 branch is a fast path, not a correctness requirement, so mutating this
    // condition away is an equivalent mutant and `sbt stryker` will always report it as a
    // survivor. The general path yields the same answer: `data.last` is `data(0)`, so
    // `updated(0, data.last)` is the original vector, `.init` empties it, and
    // `siftDown(Vector.empty, 0)` returns at once (`left` and `right` both exceed `n = 0`).
    // What the branch buys is two skipped allocations on the last removal of a drain.
    if data.size == 1 then
      (min, copy(data = Vector.empty))
    else
      (min, copy(data = siftDown(data.updated(0, data.last).init, 0)))

  // -----------------------------------------------------------------------
  // Private helpers
  // -----------------------------------------------------------------------

  @tailrec
  private def siftUp(v: Vector[T], i: Int): Vector[T] =
    // Like the size-1 branch in `removeMin`, this guard is an optimisation rather than a
    // correctness requirement, so it survives mutation permanently. At `i == 0` the else branch
    // computes `parent = (0 - 1) / 2`, which is 0 -- integer division truncates toward zero --
    // and `ord.lteq(v(0), v(0))` then holds for any lawful Ordering, so it returns without
    // recursing. Keep the guard regardless: it saves a comparison, and it is the only thing
    // standing between a caller's non-reflexive Ordering and an infinite sift.
    if i == 0 then v
    else
      val parent = (i - 1) / 2
      if ord.lteq(v(parent), v(i)) then v
      else siftUp(v.updated(i, v(parent)).updated(parent, v(i)), parent)

  @tailrec
  private def siftDown(v: Vector[T], i: Int): Vector[T] =
    val left = 2 * i + 1
    val right = 2 * i + 2
    val n = v.size
    val smallest =
      if left < n && ord.lt(v(left), v(i)) then left else i
    val smallest2 =
      if right < n && ord.lt(v(right), v(smallest)) then right else smallest
    if smallest2 == i then v
    else siftDown(v.updated(i, v(smallest2)).updated(smallest2, v(i)), smallest2)

private[core] object BinaryHeap:
  def empty[T: Ordering]: BinaryHeap[T] = BinaryHeap(Vector.empty)
