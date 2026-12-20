package com.phasmidsoftware.visitor.core

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
  * Structural tests for the traversal engine: graphs whose shape, rather than their contents, is
  * the thing under test. None needs a type from a consuming library.
  *
  *   - '''Reconvergence before a pop''' ([[https://github.com/rchillyard/Visitor/issues/39 #39]]):
  *     a node pushed twice before either frame is popped, which is the only case in which the
  *     pop-time visited check in `dfs` and `traverseTree` fires. Children are filtered at push
  *     time, so an ordinary diamond never reaches it.
  *   - '''Cycles''', '''disconnected components''' and '''deep paths'''
  *     ([[https://github.com/rchillyard/Visitor/issues/33 #33]]): the visited set is what stops a
  *     cycle looping forever, traversal is reachability-based so other components stay unseen,
  *     and every loop is `@tailrec`, which a 100,000-node path checks directly rather than
  *     trusting the annotation.
  */
class StructuralGraphSpec extends AnyFlatSpec with Matchers:

  /** Adjacency from a map; a node not in the map has no neighbours. */
  private def graph(adjacency: Map[Int, List[Int]]): GraphNeighbours[Int] =
    (h: Int) => adjacency.getOrElse(h, Nil).iterator

  /** The root of a forest for `traverseTree`, which never visits the root itself. */
  private def root(children: List[Int]): Neighbours[String, Int] =
    (_: String) => children.iterator

  private def dfs(start: Int, order: DfsOrder = DfsOrder.Pre)(using GraphNeighbours[Int]): List[Int] =
    Traversal.dfs(start, SimpleVisitor.withQueueJournal[Int], order).result.toList

  private def bfs(start: Int)(using GraphNeighbours[Int]): List[Int] =
    Traversal.bfs(start, SimpleVisitor.withQueueJournal[Int]).result.toList

  private def bestFirst(start: Int)(using GraphNeighbours[Int]): List[Int] =
    Traversal.bestFirst(start, SimpleVisitor.withQueueJournal[Int]).result.toList

  private def tree(order: DfsOrder)(using Neighbours[String, Int], GraphNeighbours[Int]): List[Int] =
    Traversal.traverseTree("root", SimpleVisitor.withQueueJournal[Int], order).result.toList

  // ---------------------------------------------------------------------------------------------
  behavior of "a node pushed twice before either frame is popped (#39)"

  // 1 -> [2, 3], 2 -> [3]. Expanding 1 pushes 3; expanding 2 pushes 3 again, before the first 3
  // is popped. Without the pop-time check, the second frame re-expands 3 and records it twice.
  private val reconvergent: Map[Int, List[Int]] = Map(1 -> List(2, 3), 2 -> List(3))

  it should "be visited once by dfs in pre-order" in:
    given GraphNeighbours[Int] = graph(reconvergent)
    dfs(1, DfsOrder.Pre) shouldBe List(1, 2, 3)

  it should "be visited once by dfs in post-order" in:
    given GraphNeighbours[Int] = graph(reconvergent)
    dfs(1, DfsOrder.Post) shouldBe List(3, 2, 1)

  // The same shape one level down: the root yields [2, 3], and 2 -> [3].
  it should "be visited once by traverseTree in pre-order" in:
    given Neighbours[String, Int] = root(List(2, 3))
    given GraphNeighbours[Int] = graph(Map(2 -> List(3)))
    tree(DfsOrder.Pre) shouldBe List(2, 3)

  it should "be visited once by traverseTree in post-order" in:
    given Neighbours[String, Int] = root(List(2, 3))
    given GraphNeighbours[Int] = graph(Map(2 -> List(3)))
    tree(DfsOrder.Post) shouldBe List(3, 2)

  // ---------------------------------------------------------------------------------------------
  behavior of "a graph with cycles (#33)"

  // 1 -> 2 -> 3 -> 1, with a back edge 2 -> 1 and a self-loop on 3.
  private val cyclic: Map[Int, List[Int]] = Map(1 -> List(2), 2 -> List(3, 1), 3 -> List(1, 3))

  it should "terminate and visit each node once under dfs" in:
    given GraphNeighbours[Int] = graph(cyclic)
    dfs(1, DfsOrder.Pre) shouldBe List(1, 2, 3)
    dfs(1, DfsOrder.Post) shouldBe List(3, 2, 1)

  it should "terminate and visit each node once under bfs" in:
    given GraphNeighbours[Int] = graph(cyclic)
    bfs(1) shouldBe List(1, 2, 3)

  it should "terminate and visit each node once under bestFirst" in:
    given GraphNeighbours[Int] = graph(cyclic)
    bestFirst(1) shouldBe List(1, 2, 3)

  it should "terminate when the cycle does not include the start" in:
    given GraphNeighbours[Int] = graph(Map(0 -> List(1)) ++ cyclic)
    dfs(0) shouldBe List(0, 1, 2, 3)
    bfs(0) shouldBe List(0, 1, 2, 3)

  it should "terminate under traverseTree when a cycle is reachable from two roots" in:
    given Neighbours[String, Int] = root(List(1, 3))
    given GraphNeighbours[Int] = graph(cyclic)
    tree(DfsOrder.Pre) shouldBe List(1, 2, 3)

  // ---------------------------------------------------------------------------------------------
  behavior of "a disconnected graph (#33)"

  // Component A: 1 -> 2 -> 3. Component B: 10 <-> 11, with an edge 10 -> 1 into A.
  // From A, nothing in B is reachable; from B, everything is.
  private val disconnected: Map[Int, List[Int]] =
    Map(1 -> List(2), 2 -> List(3), 10 -> List(11, 1), 11 -> List(10))

  it should "not see another component under dfs" in:
    given GraphNeighbours[Int] = graph(disconnected)
    dfs(1) shouldBe List(1, 2, 3)

  it should "not see another component under bfs" in:
    given GraphNeighbours[Int] = graph(disconnected)
    bfs(1) shouldBe List(1, 2, 3)

  it should "not see another component under bestFirst" in:
    given GraphNeighbours[Int] = graph(disconnected)
    bestFirst(1) shouldBe List(1, 2, 3)

  it should "follow an edge into another component" in:
    given GraphNeighbours[Int] = graph(disconnected)
    dfs(10).toSet shouldBe Set(1, 2, 3, 10, 11)
    bfs(10) shouldBe List(10, 11, 1, 2, 3)

  it should "see only the components its roots reach under traverseTree" in:
    given Neighbours[String, Int] = root(List(2))
    given GraphNeighbours[Int] = graph(disconnected)
    tree(DfsOrder.Pre) shouldBe List(2, 3)

  // ---------------------------------------------------------------------------------------------
  behavior of "a 100,000-node path (#33)"

  // Deep enough that any non-tail-recursive loop would overflow a default thread stack.
  private val n = 100_000
  private val path: GraphNeighbours[Int] = (h: Int) => if h < n then Iterator(h + 1) else Iterator.empty
  private val oneToN: List[Int] = (1 to n).toList

  it should "be traversed by dfs in pre-order without overflowing the stack" in:
    given GraphNeighbours[Int] = path
    dfs(1, DfsOrder.Pre) shouldBe oneToN

  it should "be traversed by dfs in post-order without overflowing the stack" in:
    given GraphNeighbours[Int] = path
    dfs(1, DfsOrder.Post) shouldBe oneToN.reverse

  it should "be traversed by bfs without overflowing the stack" in:
    given GraphNeighbours[Int] = path
    bfs(1) shouldBe oneToN

  it should "be traversed by bestFirst without overflowing the stack" in:
    given GraphNeighbours[Int] = path
    bestFirst(1) shouldBe oneToN

  it should "be traversed by traverseTree without overflowing the stack" in:
    given Neighbours[String, Int] = root(List(1))
    given GraphNeighbours[Int] = path
    tree(DfsOrder.Post) shouldBe oneToN.reverse
