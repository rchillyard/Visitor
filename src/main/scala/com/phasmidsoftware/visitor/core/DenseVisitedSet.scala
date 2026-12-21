package com.phasmidsoftware.visitor.core

/**
  * A [[VisitedSet]] for numbered nodes: one array of generation stamps, shared by every version
  * (#72).
  *
  * Each version has a ''generation'', the number of nodes it has visited. Visiting a node stamps
  * its slot with the new version's generation, so a version sees exactly the nodes stamped at or
  * below its own generation. A stamp, once written, never changes, so an old version stays the set
  * it was without any rerooting: `isVisited` is one array read on every version, old or new.
  *
  * Only the newest version can stamp in place, since a stamp is the next generation. Marking from
  * an older version — using one value twice, which a traversal never does — branches: it copies the
  * stamps that version can see into a fresh array, at a cost proportional to the array.
  *
  * Reads take no lock. Each version keeps the array as it was when the version was made, which
  * holds every stamp the version can see; later stamps land in that array or in a larger copy, and
  * are all newer than the version, so it ignores them either way. Marking takes the shared
  * state's lock.
  *
  * @param stamps     the stamps as they were when this version was made
  * @param generation the newest stamp this version can see
  * @param shared     the state every version descended from one empty set shares
  * @param identity   the numbering of nodes
  * @tparam V the element type
  */
private[core] final class DenseVisitedSet[V] private(
                                                       stamps: Array[Int],
                                                       generation: Int,
                                                       shared: DenseVisitedSet.Shared,
                                                       identity: DenseNodeIdentity[V]
                                                     ) extends VisitedSet[V]:

  def isVisited(v: V): Boolean =
    val n = identity.number(v)
    n < stamps.length && {
      val s = stamps(n)
      s != 0 && s <= generation
    }

  def markVisited(v: V): VisitedSet[V] =
    if isVisited(v) then this
    else shared.synchronized {
      val n = identity.number(v)
      val next = generation + 1
      val store = if shared.latest == generation then shared else shared.branch(stamps, generation)
      store.stamp(n, next)
      new DenseVisitedSet(store.stamps, next, store, identity)
    }

  override def toString: String = s"DenseVisitedSet(generation $generation)"

private[core] object DenseVisitedSet:

  /** An empty set, with nothing stamped. */
  def empty[V](identity: DenseNodeIdentity[V]): VisitedSet[V] =
    val shared = Shared(new Array[Int](16), 0)
    new DenseVisitedSet(shared.stamps, 0, shared, identity)

  /**
    * The stamps and the newest generation, shared by a line of versions.
    *
    * @param stamps the stamp of each node, `0` where none
    * @param latest the newest generation stamped
    */
  final class Shared(var stamps: Array[Int], var latest: Int):

    /** Stamp node `n` with generation `g`, which must be `latest + 1`, growing the array if need be. */
    def stamp(n: Int, g: Int): Unit =
      if n >= stamps.length then
        val bigger = new Array[Int](math.max(n + 1, stamps.length * 2))
        System.arraycopy(stamps, 0, bigger, 0, stamps.length)
        stamps = bigger
      stamps(n) = g
      latest = g

    /** A new line, holding just the stamps that the version of generation `g` can see. */
    def branch(seen: Array[Int], g: Int): Shared =
      Shared(seen.map(s => if s <= g then s else 0), g)
