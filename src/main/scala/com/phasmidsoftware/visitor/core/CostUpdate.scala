package com.phasmidsoftware.visitor.core

/**
  * Typeclass: after a node is settled (dequeued and marked visited) and its
  * neighbours have been offered to the frontier, optionally update the
  * priorities of frontier entries that have improved.
  *
  * It keeps domain knowledge (cost maps, edge weights, predecessor edges) out of
  * [[Traversal]] itself.
  *
  * For DFS and BFS the default no-op given is resolved automatically.
  *
  * Since 1.11.0 a weighted traversal does not need this to lower priorities: an
  * [[IndexedPrioQueue]] keeps one entry per node, and offering an improved element
  * for a queued node lowers it there and then (#62). Calling
  * [[IndexedPrioQueue.decreaseKey]] here as well, as Gryphon's `CostUpdate` did,
  * is redundant at best. What remains for this typeclass is bookkeeping: Gryphon's
  * weighted traversals use it to record the cheapest predecessor edge per vertex.
  *
  * @tparam W the frontier element type (e.g. `(E, V)` for weighted traversals,
  *           or plain `V` for DFS / BFS)
  * @tparam F the frontier container type (e.g. [[PrioQueue]], [[Stack]], Queue)
  */
trait CostUpdate[W, F[_]]:
  /**
    * Given the current frontier and the node `w` that was just settled,
    * return an updated frontier with any improved priorities applied.
    *
    * @param frontier the frontier after `w`'s neighbours have been offered
    * @param w        the element that was just settled
    * @return the frontier with any `decreaseKey` updates applied
    */
  def update(frontier: F[W], w: W): F[W]

/**
  * Default no-op implementation.
  * Resolved automatically for DFS (`Stack`) and BFS (`Queue`) traversals,
  * and for any weighted traversal that does not need re-keying.
  */
given [W, F[_]]: CostUpdate[W, F] with
  def update(frontier: F[W], w: W): F[W] = frontier
