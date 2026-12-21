package com.phasmidsoftware.visitor.core

/**
  * Typeclass: a set of visited nodes, used to prevent revisiting in cycle-containing graphs.
  * Immutable — markVisited returns a new instance.
  *
  * The instances here are immutable from the outside and share mutable stamps underneath (#71):
  * see [[StampedVisitedSet]]. A traversal, which uses each set once, pays one hash probe or array
  * read per `isVisited` and nothing to copy per `markVisited`.
  *
  * @tparam V the node type
  */
trait VisitedSet[V]:
  def isVisited(v: V): Boolean
  def markVisited(v: V): VisitedSet[V]

/**
  * Companion utilities for creating [[VisitedSet]] instances.
  *
  * A `VisitedSet` records which graph nodes have already been encountered during
  * traversal so algorithms can avoid revisiting nodes, including in cyclic graphs.
  * The values returned by this companion are immutable; operations that add a node
  * produce a new `VisitedSet` rather than modifying an existing one.
  *
  * Use [[empty]] to create a set with no visited nodes, or [[from]] to wrap an
  * existing `Set` of already-visited nodes without rebuilding it element by element.
  */
object VisitedSet:
  /**
    * An empty `VisitedSet`.
    *
    * @tparam V the node type
    */
  def empty[V]: VisitedSet[V] = StampedVisitedSet.empty(NodeIdentity.element)

  /**
    * A `VisitedSet` containing exactly `visited`, built in one pass.
    *
    * Without this, a caller holding a `Set` of already-visited nodes — for instance one running
    * a traversal over each component of a graph in turn — could only rebuild a `VisitedSet` by
    * folding `markVisited` over it, making a version per element. The backing implementation is
    * private, so there was no way to do it directly. Until 1.12.1 this wrapped `visited` in O(1);
    * it now copies it into the set's stamps.
    *
    * See [[https://github.com/rchillyard/Visitor/issues/22 issue #22]]; prefer
    * [[Traversal.dfsTracking]], which hands the visited set back rather than making you rebuild
    * one at all.
    *
    * @param visited the nodes to mark as already visited
    * @tparam V the node type
    */
  def from[V](visited: Set[V]): VisitedSet[V] = StampedVisitedSet.of(NodeIdentity.element, visited)

  /**
    * A `VisitedSet` that records nodes by `identity`.
    *
    * Use this, with the same identity the frontier uses, whenever the frontier element carries
    * more than the node: a `(cost, vertex)` element, say, whose node is the vertex. Inside
    * `Traversal.bestFirstWeighted` this is done for you, from the queue's own identity.
    *
    * Given a [[DenseNodeIdentity]], the stamps are in an array rather than a hash map (#72); it
    * behaves the same.
    *
    * @param identity what makes two elements the same node
    * @tparam V the element type
    */
  def keyed[V](identity: NodeIdentity[V]): VisitedSet[V] = StampedVisitedSet.empty(identity)

/**
  * Default given: a node is the element itself.
  *
  * Until 1.11.0 there was a second, more specific given for `VisitedSet[(E, V)]` that keyed every
  * tuple on its second component. Being chosen by the shape of the type, it applied to tuples
  * that were not `(cost, vertex)` at all, so a traversal over `(x, y)` nodes saw only its start
  * (#63). Identity is now chosen, not inferred: see [[NodeIdentity]].
  */
given [V]: VisitedSet[V] = VisitedSet.empty
