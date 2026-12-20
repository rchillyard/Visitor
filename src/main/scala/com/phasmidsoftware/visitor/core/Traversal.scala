package com.phasmidsoftware.visitor.core

import scala.annotation.nowarn
import scala.collection.immutable.Queue

// ============================================================
// Traversal engine
// ============================================================

/**
  * Controls whether DFS records a node before or after processing its children.
  *
  *  - Pre:  node is recorded before its children are expanded (default)
  *  - Post: node is recorded after all its descendants (useful for topological sort)
  */
enum DfsOrder:
  case Pre, Post

/**
  * Provides traversal operations for graph-like and tree-like structures.
  *
  * `Traversal` centralizes the iterative traversal logic used by depth-first,
  * breadth-first, priority-based, and heterogeneous root-to-node traversals.
  * It delegates graph access, visited-node tracking, frontier management,
  * priority updates, and tracing to typeclass instances supplied by the caller.
  *
  * The traversal methods accumulate results through a `Visitor`, allowing the
  * same traversal engine to support simple journals, parent tracking, and other
  * visitor-defined result structures. Nodes are recorded according to the
  * semantics of the selected traversal method, and optional goal predicates may
  * terminate traversal after the matching node has been recorded.
  *
  * Homogeneous graph traversal starts from a node of the same type as all other
  * visited nodes. Tree traversal supports a heterogeneous root whose children
  * are graph nodes, making it suitable for structures where the root is not
  * itself a recordable value.
  *
  * The implementation is iterative and uses explicit frontier structures rather
  * than recursive calls, allowing traversal order to be selected by the provided
  * frontier or DFS order.
  *
  * The engine knows only about [[Frontier]], [[Neighbours]], [[VisitedSet]], [[Visitor]] and
  * [[CostUpdate]] — no domain knowledge at all, and, since a `Visitor` carries whatever it
  * needs to turn a node into a journal entry, no knowledge of [[Evaluable]] either.
  *
  * For [[traverse]], the frontier chooses the order, and nothing else about the call changes:
  *   - `F = Queue` — breadth-first
  *   - `F = Stack` — depth-first
  *   - `F = PrioQueue` — best-first (requires an `Ordering[V]` in scope)
  *
  * Two visitor events are fired during traversal:
  *   - `visit(v)` — when a node is settled, that is dequeued or popped
  *   - `discover(v, cameFrom)` — when a node is first seen as a neighbour
  *
  * NOTE that there are four independent traversal loops, which should be maintained in
  * parallel as much as possible: [[traverse]], [[traverseTree]], [[dfsTracking]] and
  * [[inOrderTracking]]. The remaining entry points delegate to one of those four.
  */
object Traversal:

  /**
    * Traverses a (homogeneous) graph structure starting from a given node, visiting nodes
    * iteratively and accumulating results into a visitor.
    *
    * After each node's neighbours are offered to the frontier, `cu.update` is called
    * to apply any priority improvements (e.g. `decreaseKey` in Dijkstra/Prim).
    * For DFS and BFS the default no-op [[CostUpdate]] is resolved automatically.
    *
    * The start node is always visited and recorded first, before any goal check or
    * frontier expansion. If `goal(start)` is true, traversal stops immediately after
    * recording the start node — no neighbours are expanded.
    *
    * For all subsequent nodes, traversal stops after recording the first node for which
    * `goal(node)` returns true — that node is recorded in the journal but its neighbours
    * are not expanded.
    *
    * `discover(neighbour, node)` is called for each unvisited neighbour before it is
    * offered to the frontier, recording the came-from relationship at discovery time.
    *
    * @param start   The starting node where the traversal begins.
    * @param visitor An instance of `Visitor` that collects results during traversal.
    * @param goal    A predicate that, when true for a visited node, halts the traversal
    *                after recording that node. Defaults to never stopping early.
    * @param nbrs    Typeclass providing the neighbours for each node.
    * @param vs      Typeclass representing the set of visited nodes to prevent revisiting.
    * @param fr      Typeclass representing the frontier structure used for traversal.
    * @param cu      Typeclass for post-settle priority updates (no-op for DFS/BFS).
    * @param initial The initial empty frontier structure for the traversal.
    * @param tracer  Typeclass for tracing the primary parametric type (`V`).
    * @return A `Visitor` instance containing the accumulated results after traversal completes.
    */
  def traverse[V, E, J <: Appendable[E, J], F[_]](
                                                             start: V,
                                                             visitor: Visitor[V, E, J],
                                                             goal: V => Boolean = (_: V) => false
                                                           )(using
                                                             nbrs: Neighbours[V, V],
                                                             vs: VisitedSet[V],
                                                             fr: Frontier[F],
                                                             cu: CostUpdate[V, F],
                                                             initial: F[V],
                                                             tracer: Tracer[V] = Tracer.silent
  ): Visitor[V, E, J] =

    tracer.trace(0, s"traverse: start=$start")

    @annotation.tailrec
    def loop(
              frontier: F[V],
              vis: Visitor[V, E, J],
              visited: VisitedSet[V]
            ): Visitor[V, E, J] =
      if fr.isEmpty(frontier) then vis
      else
        val (node, rest) = fr.take(frontier)
        if visited.isVisited(node) then loop(rest, vis, visited)
        else
          val newVisited = visited.markVisited(node)
          tracer.trace(1, s"visiting: $node")
          val newVisitor = vis.visit(node)
          if goal(node) then newVisitor
          else
            val neighbourList = nbrs.neighbours(node).filterNot(newVisited.isVisited).toList
            tracer.trace(2, s"neighbours: $neighbourList")
            // discover each unvisited neighbour before offering to frontier
            val discoveredVisitor = neighbourList.foldLeft(newVisitor)((v, n) => v.discover(n, node))
            val offered = fr.offerAll(rest)(neighbourList)
            val newFrontier = cu.update(offered, node)
            loop(newFrontier, discoveredVisitor, newVisited)

    val startVisitor = visitor.visit(start)
    if goal(start) then startVisitor
    else
      val startNeighbours = nbrs.neighbours(start).toList
      // discover start's neighbours before offering
      val discoveredVisitor = startNeighbours.foldLeft(startVisitor)((v, n) => v.discover(n, start))
      val seedOffered = fr.offerAll(initial)(startNeighbours)
      val seedFrontier = cu.update(seedOffered, start)
      loop(seedFrontier, discoveredVisitor, vs.markVisited(start))

  /**
    * Traverses a tree-like structure starting from a given root node, visiting nodes
    * as specified by the provided `Visitor`.
    *
    * NOTE: traverseTree does not visit the root `start` itself — the visitor visits nodes of
    * type `V`, and the root is an `H` — so the visitor is unseeded before the loop begins,
    * unlike `traverse` where `visitor.visit(start)` is called first.
    *
    * '''If `H` and `V` are the same type, use [[dfs]] instead: it records the start node.'''
    * This entry point exists for the heterogeneous case, where there is genuinely nothing of
    * type `V` to record for an `H` root. In the homogeneous case the root is an ordinary node,
    * and `dfs` is this same loop seeded with `Left(start)` — identical results, in both orders.
    * Note `GraphNeighbours[V]` is `Neighbours[V, V]`, so the adjacency you already have for
    * `graphNbrs` is exactly what `dfs` asks for.
    *
    * The one behavioural difference is that `dfs` calls `discover(child, node)` as it expands,
    * which `traverseTree` never does (see the NOTE below). `Visitor.discover` defaults to
    * returning `this`, so for a `SimpleVisitor` — or any visitor that has not opted into
    * came-from tracking — the two are indistinguishable; for a `ParentedVisitor`, `dfs`
    * additionally yields the parent map. See
    * [[https://github.com/rchillyard/Visitor/issues/30 issue #30]].
    *
    * The `order` parameter controls pre- or post-order recording, using the same
    * `Either`-tagged stack mechanism as `dfs`:
    *   - `Left(v)`  — expand node: mark visited, push children and a record frame
    *   - `Right(v)` — record node: call `visitor.visit(v)`
    *
    * The seed step uses `rootNbrs` (H → V) to get the initial children from the root.
    * All subsequent steps use `graphNbrs` (V → V).
    *
    * Traversal stops after recording the first `V` node for which `goal(node)`
    * returns true. The goal node is recorded in the journal but its neighbours
    * are not expanded.
    *
    * NOTE: `discover` is not called in `traverseTree` — the tree structure implies
    * the came-from relationship is already known from the tree shape.
    *
    * @param start     The root node where the traversal begins.
    * @param visitor   An instance of `Visitor` that accumulates results during the traversal.
    * @param order     DfsOrder.Pre (default) or DfsOrder.Post.
    * @param goal      A predicate that, when true for a visited node, halts the traversal
    *                  after recording that node. Defaults to never stopping early.
    * @param rootNbrs  A typeclass instance providing neighbour nodes for the root structure.
    * @param graphNbrs A typeclass instance providing neighbour nodes for the graph structure.
    * @param vs        A typeclass representing a set of visited nodes to prevent revisits.
    * @return A `Visitor` instance containing the accumulated results of the traversal.
    */
  def traverseTree[H, V, E, J <: Appendable[E, J]](
                                                              start: H,
                                                              visitor: Visitor[V, E, J],
                                                              order: DfsOrder = DfsOrder.Pre,
                                                              goal: V => Boolean = (_: V) => false
                                                            )(using
                                                              rootNbrs: Neighbours[H, V],
                                                              graphNbrs: Neighbours[V, V],
                                                              vs: VisitedSet[V],
                                                              tracer: Tracer[V] = Tracer.silent
  ): Visitor[V, E, J] =

    type Frame = Either[V, V]

    @annotation.tailrec
    def loop(
              stack: List[Frame],
              vis: Visitor[V, E, J],
              visited: VisitedSet[V]
            ): Visitor[V, E, J] =
      stack match
        case Nil =>
          vis

        case Right(node) :: rest =>
          tracer.trace(1, s"record: $node")
          val newVisitor = vis.visit(node)
          if goal(node) then newVisitor
          else loop(rest, newVisitor, visited)

        case Left(node) :: rest =>
          if visited.isVisited(node) then loop(rest, vis, visited)
          else
            val newVisited = visited.markVisited(node)
            val children = graphNbrs.neighbours(node).filterNot(newVisited.isVisited).toList
            tracer.trace(1, s"expand: $node  children=$children")
            val childFrames = children.map(Left(_))
            val newStack = order match
              case DfsOrder.Pre => Right(node) :: (childFrames ::: rest)
              case DfsOrder.Post => childFrames ::: (Right(node) :: rest)
            loop(newStack, vis, newVisited)

    val rootChildren = rootNbrs.neighbours(start).toList
    val rootFrames = rootChildren.map(Left(_))
    loop(rootFrames, visitor, vs)

  /**
    * Depth-first search with configurable pre- or post-order recording.
    *
    * The internal stack holds `Either[V, V]` frames:
    *   - `Left(v)`  means "expand v — push its children and a record frame"
    *   - `Right(v)` means "record v in the visitor now"
    *
    * Pre-order:  record before expanding → Right(v) on top, visited first.
    * Post-order: record after expanding  → children expanded before v is recorded.
    *
    * `discover(child, node)` is called for each unvisited child at expand time
    * (the `Left(node)` branch), before the child frames are pushed to the stack.
    * This records the came-from relationship at the point of discovery.
    *
    * The goal predicate is checked on `Right` (record) frames — i.e. after a node
    * is visited. Traversal halts after recording the first node satisfying `goal`;
    * its remaining siblings and their subtrees are not visited.
    *
    * @param order DfsOrder.Pre (default) or DfsOrder.Post
    * @param goal  optional early-termination predicate. Defaults to never stopping early.
    */
  def dfs[V, E, J <: Appendable[E, J]](
                                                  start: V,
                                                  visitor: Visitor[V, E, J],
                                                  order: DfsOrder = DfsOrder.Pre,
                                                  goal: V => Boolean = (_: V) => false
                                                )(using
                                                  nbrs: GraphNeighbours[V],
                                                  vs: VisitedSet[V],
                                                  tracer: Tracer[V] = Tracer.silent
  ): Visitor[V, E, J] =
    dfsTracking(start, visitor, vs, order, goal).visitor

  /**
    * Depth-first search that also returns the [[VisitedSet]] it built.
    *
    * `dfs` necessarily constructs a visited set — that is how it avoids revisiting — and then
    * throws it away. A caller running DFS repeatedly over the components of a graph has to know
    * what the previous run reached, and so must reconstruct it: `V` redundant `markVisited`
    * calls across a sort, each allocating, to rebuild something the engine already had.
    *
    * This entry point hands it back instead, so the next component can start from it:
    *
    * The visited set is an ordinary parameter, not a `using` one, precisely so that carrying it
    * forward reads naturally. Supplying it through the `using` clause would have forced the
    * caller to name the `Tracer` as well, since a partial explicit `using` list cannot be
    * completed from defaults.
    *
    * {{{
    * var seen = VisitedSet.empty[V]
    * for start <- roots if !seen.isVisited(start) do
    *   val out = Traversal.dfsTracking(start, visitor, seen)
    *   seen = out.visited
    * }}}
    *
    * See [[https://github.com/rchillyard/Visitor/issues/22 issue #22]].
    *
    * @param goal optional early-termination predicate. Defaults to never stopping early.
    * @return the visitor and the visited set, as a [[Traversed]]
    */
  def dfsTracking[V, E, J <: Appendable[E, J]](
                                                  start: V,
                                                  visitor: Visitor[V, E, J],
                                                  vs: VisitedSet[V],
                                                  order: DfsOrder = DfsOrder.Pre,
                                                  goal: V => Boolean = (_: V) => false
                                                )(using
                                                  nbrs: GraphNeighbours[V],
                                                  tracer: Tracer[V] = Tracer.silent
  ): Traversed[V, E, J] =

    tracer.trace(0, s"dfs ($order): start=$start")

    type Frame = Either[V, V]

    @annotation.tailrec
    def loop(
              stack: List[Frame],
              vis: Visitor[V, E, J],
              visited: VisitedSet[V]
            ): Traversed[V, E, J] =
      stack match
        case Nil =>
          Traversed(vis, visited)

        case Right(node) :: rest =>
          tracer.trace(1, s"record: $node")
          val newVisitor = vis.visit(node)
          if goal(node) then Traversed(newVisitor, visited)
          else loop(rest, newVisitor, visited)

        case Left(node) :: rest =>
          if visited.isVisited(node) then loop(rest, vis, visited)
          else
            val newVisited = visited.markVisited(node)
            val children = nbrs.neighbours(node).filterNot(newVisited.isVisited).toList
            tracer.trace(1, s"expand: $node  children=$children")
            // discover each child before pushing to stack
            val discoveredVis = children.foldLeft(vis)((v, child) => v.discover(child, node))
            val childFrames = children.map(Left(_))
            val newStack = order match
              case DfsOrder.Pre => Right(node) :: (childFrames ::: rest)
              case DfsOrder.Post => childFrames ::: (Right(node) :: rest)
            loop(newStack, discoveredVis, newVisited)

    // discover start's children before beginning
    val startChildren = nbrs.neighbours(start).toList
    val discoveredVisitor = startChildren.foldLeft(visitor)((v, child) => v.discover(child, start))
    loop(List(Left(start)), discoveredVisitor, vs)

  /**
    * In-order depth-first traversal of a binary tree: left subtree, then the node, then right
    * subtree. Over a binary search tree this is the traversal that yields the sorted sequence.
    *
    * This is a separate entry point rather than a third [[DfsOrder]] case because it asks for
    * strictly more than `Pre` and `Post` do. Those are defined for any [[GraphNeighbours]];
    * in-order is not, because it needs to know which side a child is on. A node with one child
    * is the case that matters: left-only and right-only give different sequences, and an
    * `Iterator[V]` of children cannot tell them apart — so counting the children would admit
    * precisely the case that breaks. [[BinaryNeighbours]] asserts the property in the type
    * instead, which is why no guard appears below and why this traversal is total: a node with
    * no children degenerates to pre = in = post, and a node with one is resolved by the
    * instance saying which side it is on.
    *
    * In-order has a meaning on a tree, not on a graph. The revisit guard keeps the traversal
    * terminating and well defined on a structure with a shared subtree or a cycle, but a child
    * reached twice is expanded only once, so the result is then no longer the sorted order of a
    * search tree.
    *
    * See [[https://github.com/rchillyard/Visitor/issues/48 issue #48]].
    *
    * @param start   the node to start from.
    * @param visitor the visitor that accumulates results during the traversal.
    * @param goal    a predicate that, when true for a recorded node, halts the traversal after
    *                recording it. Defaults to never stopping early.
    * @param nbrs    the binary adjacency: which child is the left one, and which the right.
    * @param vs      the set of visited nodes, preventing revisits.
    * @param tracer  typeclass for tracing the node type.
    * @tparam V the node type.
    * @tparam E the journal's element type.
    * @tparam J the journal type.
    * @return the visitor, its journal holding the nodes in in-order.
    */
  def inOrder[V, E, J <: Appendable[E, J]](
                                                      start: V,
                                                      visitor: Visitor[V, E, J],
                                                      goal: V => Boolean = (_: V) => false
                                                    )(using
                                                      nbrs: BinaryNeighbours[V],
                                                      vs: VisitedSet[V],
                                                      tracer: Tracer[V] = Tracer.silent
  ): Visitor[V, E, J] =
    inOrderTracking(start, visitor, vs, goal).visitor

  /**
    * In-order traversal that also returns the [[VisitedSet]] it built, as [[dfsTracking]] does
    * for depth-first. See [[inOrder]] for what in-order means here and why it requires a
    * [[BinaryNeighbours]], and [[dfsTracking]] for why the visited set is an ordinary parameter
    * rather than a `using` one.
    *
    * The stack holds the same `Either`-tagged frames as [[dfsTracking]]:
    *   - `Left(v)`  — expand `v`: push its left child, a record frame for `v`, then its right
    *   - `Right(v)` — record `v` in the visitor now
    *
    * so that the record frame sits between the two subtrees rather than before or after both.
    *
    * `discover(child, node)` is called for each unvisited child at expand time, as in
    * [[dfsTracking]], so a [[ParentedVisitor]] behaves the same way in all three orders.
    *
    * @param start   the node to start from.
    * @param visitor the visitor that accumulates results during the traversal.
    * @param vs      the set of visited nodes to begin from.
    * @param goal    a predicate that, when true for a recorded node, halts the traversal after
    *                recording it. Defaults to never stopping early.
    * @param nbrs    the binary adjacency.
    * @param tracer  typeclass for tracing the node type.
    * @tparam V the node type.
    * @tparam E the journal's element type.
    * @tparam J the journal type.
    * @return the visitor and the visited set, as a [[Traversed]].
    */
  def inOrderTracking[V, E, J <: Appendable[E, J]](
                                                      start: V,
                                                      visitor: Visitor[V, E, J],
                                                      vs: VisitedSet[V],
                                                      goal: V => Boolean = (_: V) => false
                                                    )(using
                                                      nbrs: BinaryNeighbours[V],
                                                      tracer: Tracer[V] = Tracer.silent
  ): Traversed[V, E, J] =

    tracer.trace(0, s"inOrder: start=$start")

    type Frame = Either[V, V]

    @annotation.tailrec
    def loop(
              stack: List[Frame],
              vis: Visitor[V, E, J],
              visited: VisitedSet[V]
            ): Traversed[V, E, J] =
      stack match
        case Nil =>
          Traversed(vis, visited)

        case Right(node) :: rest =>
          tracer.trace(1, s"record: $node")
          val newVisitor = vis.visit(node)
          if goal(node) then Traversed(newVisitor, visited)
          else loop(rest, newVisitor, visited)

        case Left(node) :: rest =>
          if visited.isVisited(node) then loop(rest, vis, visited)
          else
            val newVisited = visited.markVisited(node)
            val l = nbrs.left(node).filterNot(newVisited.isVisited)
            val r = nbrs.right(node).filterNot(newVisited.isVisited)
            tracer.trace(1, s"expand: $node  left=$l right=$r")
            // discover each child before pushing to stack
            val discoveredVis = (l.iterator ++ r.iterator).foldLeft(vis)((v, child) => v.discover(child, node))
            val leftFrames: List[Frame] = l.toList.map(Left(_))
            val rightFrames: List[Frame] = r.toList.map(Left(_))
            loop(leftFrames ::: (Right(node) :: rightFrames ::: rest), discoveredVis, newVisited)

    // NOTE: unlike `dfsTracking`, start's children are not discovered here before the loop
    // begins. The loop's own `Left(start)` branch discovers them, so seeding as well would
    // announce each of them twice.
    loop(List(Left(start)), visitor, vs)

  /**
    * Breadth-first search traversal.
    *
    * `discover(neighbour, node)` is called for each unvisited neighbour before
    * it is offered to the frontier, recording the came-from relationship at
    * discovery time.
    *
    * @param goal optional early-termination predicate. Defaults to never stopping early.
    */
  def bfs[V, E, J <: Appendable[E, J]](
                                                  start: V,
                                                  visitor: Visitor[V, E, J],
                                                  goal: V => Boolean = (_: V) => false
                                                )(using
                                                  nbrs: GraphNeighbours[V],
                                                  vs: VisitedSet[V],
                                                  tracer: Tracer[V] = Tracer.silent
                                                ): Visitor[V, E, J] =
    given Queue[V] = Queue.empty

    traverse[V, E, J, Queue](start, visitor, goal)

  /**
    * Best-first / min-priority-queue traversal. Smallest element dequeued first.
    * Requires Ordering[V] in scope.
    *
    * @param goal optional early-termination predicate. Defaults to never stopping early.
    */
  def bestFirst[V: Ordering, E, J <: Appendable[E, J]](
                                                                  start: V,
                                                                  visitor: Visitor[V, E, J],
                                                                  goal: V => Boolean = (_: V) => false
                                                                )(using
                                                                  nbrs: GraphNeighbours[V],
                                                                  vs: VisitedSet[V],
                                                                  tracer: Tracer[V] = Tracer.silent
  ): Visitor[V, E, J] =
    given PrioQueue[V] = PrioQueue.empty[V]
    traverse[V, E, J, PrioQueue](start, visitor, goal)

  /**
    * Best-first / max-priority-queue traversal. Largest element dequeued first.
    * Requires Ordering[V] in scope.
    *
    * @param goal optional early-termination predicate. Defaults to never stopping early.
    */
  def bestFirstMax[V: Ordering, E, J <: Appendable[E, J]](
                                                                     start: V,
                                                                     visitor: Visitor[V, E, J],
                                                                     goal: V => Boolean = (_: V) => false
                                                                   )(using
                                                                     nbrs: GraphNeighbours[V],
                                                                     vs: VisitedSet[V],
                                                                     tracer: Tracer[V] = Tracer.silent
  ): Visitor[V, E, J] =
    given PrioQueue[V] = PrioQueue.emptyMax[V]
    traverse[V, E, J, PrioQueue](start, visitor, goal)

  /**
    * Best-first traversal with an explicit `CostUpdate` — for Dijkstra and Prim.
    *
    * The frontier element type `W` is typically `(E, V)` where `E` is the cost
    * type and `V` is the vertex type. The caller supplies:
    *   - `start`: the seed element, e.g. `(zero, startVertex)`
    *   - a `given IndexedPrioQueue[W] = IndexedPrioQueue.empty[W]` (always empty;
    *     `traverse` seeds the frontier from `start`'s neighbours), built with the
    *     [[NodeIdentity]] that says what a node is — `NodeIdentity.bySecond` for
    *     `(cost, vertex)` elements
    *   - optionally a `given CostUpdate[W, IndexedPrioQueue]`, for bookkeeping after
    *     each settle; the queue lowers improved entries itself as they are offered
    *   - `Neighbours[W, W]` expanding `(cost, vertex)` to `(newCost, neighbour)` pairs
    *
    * ==The visited set comes from the queue==
    *
    * There is no `VisitedSet` parameter: the visited set is built from `initial`'s own
    * identity, so the frontier and the visited set cannot disagree about what a node is.
    * Until 1.11.0 they were supplied separately and did disagree, the queue keying
    * `(cost, vertex)` on the whole pair and the visited set on the vertex, so the frontier
    * held one entry per edge (#62).
    *
    * NOTE: `discover` is not called in `bestFirstWeighted` — the came-from
    * relationship for weighted traversals is already tracked via the `pred` map
    * inside `WeightedTraversal.CostUpdate`.
    *
    * @param goal optional early-termination predicate.
    */
  // The Ordering bound isn't used here, but it stays so that the method's signature (and binary API) doesn't change.
  @nowarn("msg=unused implicit parameter")
  def bestFirstWeighted[W: Ordering, E, J <: Appendable[E, J]](
                                                                          start: W,
                                                                          visitor: Visitor[W, E, J],
                                                                          goal: W => Boolean = (_: W) => false
                                                                        )(using
                                                                          nbrs: GraphNeighbours[W],
                                                                          cu: CostUpdate[W, IndexedPrioQueue],
                                                                          initial: IndexedPrioQueue[W],
                                                                          tracer: Tracer[W] = Tracer.silent
  ): Visitor[W, E, J] =
    // Passed explicitly, not as a local given, so that nothing about given priority can put the
    // package's default (element-keyed) visited set in its place.
    traverse[W, E, J, IndexedPrioQueue](start, visitor, goal)(using
      nbrs, VisitedSet.keyed(initial.identity), summon[Frontier[IndexedPrioQueue]], cu, initial, tracer)