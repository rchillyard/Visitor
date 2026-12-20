package com.phasmidsoftware.visitor.core

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
  * Traversals over tuple-valued nodes. See #63.
  *
  * Until 1.11.0 a `VisitedSet[(E, V)]` given, meant for weighted traversals' `(cost, vertex)`
  * elements, keyed every tuple on its second component. Grid cells share second components, so
  * on this strip both traversals stopped at the first cell. The default visited set now treats
  * the whole tuple as the node.
  */
class TupleNodeSpec extends AnyFlatSpec with Matchers:

  // A 3x1 strip of grid cells: (0,0) -> (1,0) -> (2,0). Every node has the same second component.
  given GraphNeighbours[(Int, Int)] with
    def neighbours(n: (Int, Int)): Iterator[(Int, Int)] =
      if n._1 < 2 then Iterator((n._1 + 1, n._2)) else Iterator.empty

  given Evaluable[(Int, Int), (Int, Int)] with
    def evaluate(v: (Int, Int)): Option[(Int, Int)] = Some(v)

  "dfs over (x, y) nodes" should "visit all three cells" in :
    val visitor = JournaledVisitor.withQueueJournal[(Int, Int), (Int, Int)]
    val visited = Traversal.dfs((0, 0), visitor).result.map(_._1).toList
    visited shouldBe List((0, 0), (1, 0), (2, 0))

  "bfs over (x, y) nodes" should "visit all three cells" in :
    val visitor = JournaledVisitor.withQueueJournal[(Int, Int), (Int, Int)]
    val visited = Traversal.bfs((0, 0), visitor).result.map(_._1).toList
    visited shouldBe List((0, 0), (1, 0), (2, 0))
