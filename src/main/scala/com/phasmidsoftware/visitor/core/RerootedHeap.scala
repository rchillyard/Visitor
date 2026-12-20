package com.phasmidsoftware.visitor.core

import scala.collection.mutable

// ============================================================
// The mutable heap behind IndexedPrioQueue, made persistent by rerooting (#67)
//
// Three small pieces, each with one job:
//   HeapChange  -- one primitive write, which knows how to say what undoes it
//   HeapStore   -- the mutable array and index, and the heap algorithms over them
//   HeapVersion -- one queue value's view of the store, and the rerooting that keeps it valid
// ============================================================

/**
  * One primitive write to a [[HeapStore]]. Every change the store makes is one of these, and
  * performing one yields another that undoes it — which is the whole of what rerooting needs.
  */
private[core] enum HeapChange[+T]:
  /** Put `t` at position `i` of the heap array, and index it there. */
  case SetAt(i: Int, t: T)
  /** Append `t` to the heap array, and index it there. */
  case Append(t: T)
  /** Remove the last element of the heap array, and its index entry if that still points there. */
  case RemoveLast
  /** Record that the node with this key is at `position`. */
  case PutKey(key: Any, position: Int)
  /** Forget the node with this key. */
  case RemoveKey(key: Any)

/**
  * A binary min-heap in a mutable array, with a mutable index from each node's key to its
  * position: the representation [[IndexedPrioQueue]] wants, and could not have while every
  * operation had to leave its predecessor intact.
  *
  * Every write goes through [[perform]], which returns the change that undoes it, and those
  * inverses are logged. [[HeapVersion]] takes the log at the end of each queue operation, and
  * that is what lets an older queue value get its state back.
  *
  * The algorithms are those of [[BinaryHeap]], 0-indexed (children of `i` at `2i+1` and `2i+2`),
  * sifting a hole rather than swapping, so that a level costs one write.
  *
  * The index is maintained by the array writes themselves: writing an element at a position also
  * indexes it there. Undoing writes in reverse order therefore restores the index along with the
  * array, because each undo re-indexes the element it puts back, and the last undo to touch an
  * element puts it back where it started. Only removing a key needs a change of its own. This
  * relies on the algorithms never overwriting a duplicate copy of an element before its original
  * slot, which none of them do; [[consistent]] checks the result in the tests.
  *
  * Not thread-safe by itself: [[HeapVersion]] holds the lock.
  *
  * @param ord      the heap ordering; the minimum is at position 0
  * @param identity what makes two elements the same node, and so the key of the index
  * @tparam T the element type
  */
private[core] final class HeapStore[T](val ord: Ordering[T], val identity: NodeIdentity[T]):

  private val data = mutable.ArrayBuffer.empty[T]
  private val index = mutable.HashMap.empty[Any, Int]

  // Inverses of the writes since the log was last taken, the most recent first: so applying
  // them in list order undoes the writes in reverse.
  private var log: List[HeapChange[T]] = Nil

  def size: Int = data.size

  def isEmpty: Boolean = data.isEmpty

  def head: T =
    require(data.nonEmpty, "head on empty heap")
    data(0)

  def contains(t: T): Boolean = index.contains(identity.key(t))

  /** The elements in heap-array order: for tests and `toString`, not for traversal. */
  def elements: Seq[T] = data.toSeq

  /** Whether the index is exactly the array's positions: for tests. */
  def consistent: Boolean =
    index.size == data.size && data.indices.forall(i => index.get(identity.key(data(i))).contains(i))

  /**
    * Perform one change, without logging it, and return the change that undoes it. Rerooting
    * calls this directly; the heap operations below call it through [[write]], which logs.
    */
  def perform(c: HeapChange[T]): HeapChange[T] = c match
    case HeapChange.SetAt(i, t) =>
      val old = data(i)
      data(i) = t
      index(identity.key(t)) = i
      HeapChange.SetAt(i, old)
    case HeapChange.Append(t) =>
      data += t
      index(identity.key(t)) = data.size - 1
      HeapChange.RemoveLast
    case HeapChange.RemoveLast =>
      val last = data.size - 1
      val t = data.remove(last)
      // If the element was copied elsewhere first, its index entry already points there.
      val k = identity.key(t)
      if index.get(k).contains(last) then index -= k
      HeapChange.Append(t)
    case HeapChange.PutKey(k, p) =>
      // Only ever the undo of a RemoveKey, so what undoes it is that RemoveKey. Asking the index
      // instead would be wrong: an undone SetAt may already have put the key back, and the redo
      // would then never remove it.
      index(k) = p
      HeapChange.RemoveKey(k)
    case HeapChange.RemoveKey(k) =>
      // Removing an absent key changes nothing, so its inverse is another no-op.
      index.remove(k).fold[HeapChange[T]](HeapChange.RemoveKey(k))(HeapChange.PutKey(k, _))

  /** Hand over the inverses logged since the last call, and start a fresh log. */
  def takeLog(): List[HeapChange[T]] =
    val l = log
    log = Nil
    l

  // -----------------------------------------------------------------------
  // Queue operations, each a handful of logged writes
  // -----------------------------------------------------------------------

  /** As `IndexedPrioQueue.offer`: insert, or lower the queued entry if `t` sorts strictly first. */
  def offer(t: T): Unit =
    index.get(identity.key(t)) match
      case None =>
        write(HeapChange.Append(t))
        siftUp(data.size - 1, t)
      case Some(i) =>
        lower(i, t)

  /** As `IndexedPrioQueue.take`: remove and return the minimum. Requires a non-empty heap. */
  def take(): T =
    require(data.nonEmpty, "take on empty heap")
    val min = data(0)
    write(HeapChange.RemoveKey(identity.key(min)))
    val last = data(data.size - 1)
    write(HeapChange.RemoveLast)
    if data.nonEmpty then siftDown(0, last)
    min

  /** As `IndexedPrioQueue.decreaseKey`, with its rules: see there. */
  def decreaseKey(oldT: T, newT: T): Unit =
    val oldKey = identity.key(oldT)
    index.get(oldKey) match
      case None =>
      case Some(i) if ord.lteq(data(i), newT) =>
      // Not an improvement: a no-op, whatever newT is -- checked first, so that a harmless call
      // is never refused.
      case Some(i) =>
        val newKey = identity.key(newT)
        require(newKey == oldKey || !index.contains(newKey), s"decreaseKey: $newT is already queued as a separate entry")
        lower(i, newT)

  // -----------------------------------------------------------------------
  // The heap algorithms
  // -----------------------------------------------------------------------

  /**
    * Replace the entry at `i` with `t` and sift it up, if `t` sorts strictly first; otherwise do
    * nothing. Sifting up alone is enough only because of that guard: a lowered key can only move
    * towards the root.
    */
  private def lower(i: Int, t: T): Unit =
    if !ord.lteq(data(i), t) then
      val oldKey = identity.key(data(i))
      if identity.key(t) != oldKey then write(HeapChange.RemoveKey(oldKey))
      siftUp(i, t)

  /** Settle `t` at or above position `start`, moving larger parents down into the hole. */
  private def siftUp(start: Int, t: T): Unit =
    var i = start
    var continue = true
    while continue && i > 0 do
      val parent = (i - 1) / 2
      val p = data(parent)
      if ord.lt(t, p) then
        write(HeapChange.SetAt(i, p))
        i = parent
      else continue = false
    write(HeapChange.SetAt(i, t))

  /** Settle `t` at or below position `start`, moving smaller children up into the hole. */
  private def siftDown(start: Int, t: T): Unit =
    var i = start
    var continue = true
    val n = data.size
    while continue do
      val left = 2 * i + 1
      if left >= n then continue = false
      else
        val right = left + 1
        val child = if right < n && ord.lt(data(right), data(left)) then right else left
        val c = data(child)
        if ord.lt(c, t) then
          write(HeapChange.SetAt(i, c))
          i = child
        else continue = false
    write(HeapChange.SetAt(i, t))

  private def write(c: HeapChange[T]): Unit =
    log = perform(c) :: log

/**
  * One queue value's handle on a shared [[HeapStore]] — Baker's rerooting.
  *
  * Exactly one version of a store is ''current'': the store's contents are its contents. Every
  * other version holds `undo`, the changes that turn the store from `newer`'s state into its own,
  * and a pointer to `newer`. Following `newer` from any version always reaches the current one.
  *
  * [[reroot]] makes a version current. It walks to the current version and back, applying each
  * `undo` log to the store and leaving behind, on the version it just left, the log that redoes
  * it, so the pointers come out reversed. A queue used linearly — each value used once, then
  * dropped for its successor, which is what a traversal does — always finds its version current,
  * and rerooting costs nothing. An older value still works, at a cost proportional to the number
  * of writes between it and the current one.
  *
  * Every public operation of the queue takes the store's lock, because rerooting writes to shared
  * state even when the queue is only read: two threads holding different versions of one queue
  * must not reroot at the same time.
  *
  * @param store the store shared by every version descended from one empty queue
  * @tparam T the element type
  */
private[core] final class HeapVersion[T] private(val store: HeapStore[T]):

  private var undo: List[HeapChange[T]] = Nil
  private var newer: HeapVersion[T] | Null = null

  /**
    * Run `op` against this version's state, then return the version for the state it leaves.
    *
    * If `op` changed nothing, that is this version, and no new one is made: a no-op offer leaves
    * the queue value as it was, as it always has.
    */
  def advance[A](op: HeapStore[T] => A): (A, HeapVersion[T]) = store.synchronized {
    reroot()
    val a = op(store)
    store.takeLog() match
      case Nil => (a, this)
      case log =>
        val next = new HeapVersion(store)
        undo = log
        newer = next
        (a, next)
  }

  /** Read this version's state without changing it. */
  def read[A](f: HeapStore[T] => A): A = store.synchronized {
    reroot()
    f(store)
  }

  /**
    * Make this version current. Iterative, since a version can be many operations old and the
    * walk is as long as the chain.
    */
  private def reroot(): Unit =
    if newer != null then
      // The versions between this one and the current one, nearest the current first.
      var path: List[HeapVersion[T]] = Nil
      var v: HeapVersion[T] = this
      while v.newer != null do
        path = v :: path
        v = v.newer.nn
      var current = v
      for p <- path do
        // p's undo log turns current's state into p's. Apply it, keeping the inverses, which
        // turn p's state back into current's, and hand them to current.
        val redo = p.undo.foldLeft(List.empty[HeapChange[T]])((acc, c) => store.perform(c) :: acc)
        current.undo = redo
        current.newer = p
        p.undo = Nil
        p.newer = null
        current = p

private[core] object HeapVersion:
  /** The only version of a new, empty store. */
  def empty[T](ord: Ordering[T], identity: NodeIdentity[T]): HeapVersion[T] =
    new HeapVersion(new HeapStore(ord, identity))
