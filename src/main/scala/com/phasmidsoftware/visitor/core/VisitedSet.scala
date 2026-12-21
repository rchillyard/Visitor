package com.phasmidsoftware.visitor.core

/**
  * Typeclass: a set of visited nodes, used to prevent revisiting in cycle-containing graphs.
  * Immutable — markVisited returns a new instance.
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
  def empty[V]: VisitedSet[V] = KeyedVisitedSet(Set.empty, NodeIdentity.element)

  /**
    * A `VisitedSet` containing exactly `visited`, built in O(1).
    *
    * Without this, a caller holding a `Set` of already-visited nodes — for instance one running
    * a traversal over each component of a graph in turn — could only rebuild a `VisitedSet` by
    * folding `markVisited` over it, allocating once per element. The backing implementation is
    * private, so there was no way to do it directly.
    *
    * See [[https://github.com/rchillyard/Visitor/issues/22 issue #22]]; prefer
    * [[Traversal.dfsTracking]], which hands the visited set back rather than making you rebuild
    * one at all.
    *
    * @param visited the nodes to mark as already visited
    * @tparam V the node type
    */
  def from[V](visited: Set[V]): VisitedSet[V] = KeyedVisitedSet(visited.toSet[Any], NodeIdentity.element)

  /**
    * A `VisitedSet` that records nodes by `identity`.
    *
    * Use this, with the same identity the frontier uses, whenever the frontier element carries
    * more than the node: a `(cost, vertex)` element, say, whose node is the vertex. Inside
    * `Traversal.bestFirstWeighted` this is done for you, from the queue's own identity.
    *
    * Given a [[DenseNodeIdentity]], the set is an array of generation stamps rather than a hash
    * set (#72); it behaves the same, immutable from the outside.
    *
    * @param identity what makes two elements the same node
    * @tparam V the element type
    */
  def keyed[V](identity: NodeIdentity[V]): VisitedSet[V] = identity match
    case d: DenseNodeIdentity[V] @unchecked => DenseVisitedSet.empty(d)
    case _ => KeyedVisitedSet(Set.empty, identity)

/**
  * Default given: a node is the element itself.
  *
  * Until 1.11.0 there was a second, more specific given for `VisitedSet[(E, V)]` that keyed every
  * tuple on its second component. Being chosen by the shape of the type, it applied to tuples
  * that were not `(cost, vertex)` at all, so a traversal over `(x, y)` nodes saw only its start
  * (#63). Identity is now chosen, not inferred: see [[NodeIdentity]].
  */
given [V]: VisitedSet[V] = VisitedSet.empty

/**
  * The one `VisitedSet` implementation: an immutable set of node keys, as `identity` defines them.
  *
  * It replaces `SetVisitedSet`, which was this with the element as its own key, and
  * `TupleVisitedSet`, which was this with the second component as the key and was selected by
  * type shape (#63).
  *
  * @param visited  the keys of the nodes visited so far
  * @param identity what makes two elements the same node
  * @tparam V the element type
  */
private case class KeyedVisitedSet[V](visited: Set[Any], identity: NodeIdentity[V]) extends VisitedSet[V]:
  def isVisited(v: V): Boolean = visited.contains(identity.key(v))
  def markVisited(v: V): VisitedSet[V] = copy(visited = visited + identity.key(v))
