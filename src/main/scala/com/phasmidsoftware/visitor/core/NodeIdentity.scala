package com.phasmidsoftware.visitor.core

/**
  * Typeclass: what makes two frontier elements the ''same node''.
  *
  * A traversal asks this question in two places, and they must agree. The [[VisitedSet]] asks
  * whether a node has been settled; an [[IndexedPrioQueue]] asks whether a node is already queued,
  * so that a second offer for it can lower its priority rather than add a second entry. Until
  * 1.11.0 the two answered separately: the visited set identified a weighted traversal's
  * `(cost, vertex)` elements by the vertex, while the queue identified them by the whole pair.
  * So the queue held one entry per ''edge'', most of which the visited set then discarded
  * ([[https://github.com/rchillyard/Visitor/issues/62 #62]]). A single identity, read by both,
  * makes that disagreement impossible.
  *
  * ==No default for the queue, and why==
  *
  * Identity is not inferred from the shape of the type. Until 1.11.0 a `VisitedSet[(E, V)]` given
  * keyed every tuple on its second component, which was right for `(cost, vertex)` and wrong for
  * every other pair: a depth-first search over grid cells `(x, y)` stopped at the first cell,
  * because `(1, 0)` and `(0, 0)` share a second component
  * ([[https://github.com/rchillyard/Visitor/issues/63 #63]]).
  *
  * So the choice is made where it is known. [[NodeIdentity.element]] says that a node is the element itself,
  * and is what [[VisitedSet]]'s default given uses. [[NodeIdentity.bySecond]] says that a `(cost, vertex)`
  * element's node is its vertex, and is what a weighted traversal declares. [[IndexedPrioQueue]]
  * has no default at all: building one requires a `NodeIdentity` in scope, so a weighted
  * traversal that forgets to say which identity it means fails to compile rather than silently
  * queueing one entry per edge.
  *
  * Keys are compared with `==` and hashed, so a key must have lawful equality. They are typed
  * `Any` because no caller needs more than that, and because `IndexedPrioQueue` must keep its
  * single type parameter to remain a [[Frontier]].
  *
  * @tparam W the frontier element type
  */
trait NodeIdentity[W]:

  /**
    * The node that `w` stands for.
    *
    * @param w a frontier element
    * @return its key: equal for two elements exactly when they are the same node
    */
  def key(w: W): Any

object NodeIdentity:

  /**
    * A node is the element itself. Right for any traversal whose elements carry nothing but the
    * node: depth-first and breadth-first search, and best-first search on the nodes alone.
    *
    * @tparam W the element type
    * @return the identity whose key is the element
    */
  def element[W]: NodeIdentity[W] = (w: W) => w

  /**
    * A `(cost, vertex)` element's node is its vertex; the cost is a priority, not part of what
    * the element is. Right for the weighted traversals — Dijkstra, Prim, A* — whose frontier
    * holds the best cost so far for each vertex.
    *
    * @tparam E the cost type
    * @tparam V the vertex type
    * @return the identity whose key is the second component
    */
  def bySecond[E, V]: NodeIdentity[(E, V)] = (w: (E, V)) => w._2

  /**
    * A node is the element itself, and the element is already its number. Like [[element]], but
    * an [[IndexedPrioQueue]] and a [[VisitedSet]] keyed on it keep arrays instead of hash maps.
    *
    * @return the dense identity whose number is the element
    */
  def dense: DenseNodeIdentity[Int] = (w: Int) => w

  /**
    * A `(cost, vertex)` element's node is its vertex, and the vertex is already its number. Like
    * [[bySecond]], for vertices numbered `0 … n-1`; see [[DenseNodeIdentity]].
    *
    * @tparam E the cost type
    * @return the dense identity whose number is the second component
    */
  def bySecondDense[E]: DenseNodeIdentity[(E, Int)] = (w: (E, Int)) => w._2

/**
  * A [[NodeIdentity]] whose nodes are numbered: each node has a small non-negative `Int`, the same
  * for every element that stands for it.
  *
  * An [[IndexedPrioQueue]] built with one keeps its position index in an `Array[Int]`, and
  * [[VisitedSet.keyed]] given one returns a set backed by an array, so each lookup is one array
  * read instead of a hash and a probe (#72). Nothing else changes: declaring the identity is the
  * whole of the choice.
  *
  * The arrays grow on demand to the largest number seen, so no count is needed up front. But the
  * numbers should be dense — `0 … n-1`, or close to it — because memory is proportional to the
  * largest number, not to how many nodes there are. This is not checked. A negative number fails
  * with an `ArrayIndexOutOfBoundsException`.
  *
  * @tparam W the frontier element type
  */
trait DenseNodeIdentity[W] extends NodeIdentity[W]:

  /**
    * The number of `w`'s node.
    *
    * @param w a frontier element
    * @return a small non-negative number: equal for two elements exactly when they are the same node
    */
  def number(w: W): Int

  /** The number, as the key: so a dense identity still works wherever a plain one is expected. */
  final def key(w: W): Any = number(w)
