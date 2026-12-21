package com.phasmidsoftware.visitor.core

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
  * `Traversal.bestFirstWeighted` driven directly, as Dijkstra, without Gryphon. See #62.
  *
  * The frontier element is `(cost, vertex)`. The traversal offers every neighbour it generates,
  * improving or not, so what keeps the frontier to one entry per vertex is the queue's identity:
  * [[NodeIdentity.bySecond]]. Before 1.11.0 the queue keyed on the whole pair and, on a complete
  * graph, held an entry for nearly every edge.
  *
  * The graph is a complete digraph on `n` vertices with pseudo-random weights, so that almost every
  * vertex is reached many times at many different costs: the worst case for the old behaviour.
  */
class WeightedFrontierSpec extends AnyFlatSpec with Matchers:

  private val n = 40

  /** A deterministic weight in 1..1000 for each ordered pair, distinct enough to avoid ties. */
  private def weight(from: Int, to: Int): Int = ((from * 7919 + to * 104729) % 997) + 1 + (from + to) % 3

  private type W = (Int, Int) // (cost so far, vertex)

  private given Ordering[W] = Ordering.by(_._1)

  private given NodeIdentity[W] = NodeIdentity.bySecond

  private given GraphNeighbours[W] with
    def neighbours(w: W): Iterator[W] =
      Iterator.range(0, n).filter(_ != w._2).map(u => (w._1 + weight(w._2, u), u))

  private given Evaluable[W, Int] with
    def evaluate(w: W): Option[Int] = Some(w._1)

  /** Records the frontier's largest size, as seen after each settle. */
  private class FrontierWatch extends CostUpdate[W, IndexedPrioQueue]:
    var largest: Int = 0

    def update(frontier: IndexedPrioQueue[W], w: W): IndexedPrioQueue[W] =
      largest = math.max(largest, frontier.size)
      frontier

  /** Run the traversal from vertex 0; return the cost at which each vertex was settled. */
  private def run(watch: FrontierWatch, identity: NodeIdentity[W] = summon[NodeIdentity[W]]): List[W] =
    given CostUpdate[W, IndexedPrioQueue] = watch
    given IndexedPrioQueue[W] = IndexedPrioQueue.empty[W](using summon[Ordering[W]], identity)
    Traversal.bestFirstWeighted((0, 0), JournaledVisitor.withQueueJournal[W, Int]).result.map(_._1).toList

  /** Shortest distances from 0 by Bellman-Ford, independently of the code under test. */
  private lazy val expected: Map[Int, Int] =
    val init = Map(0 -> 0) ++ (1 until n).map(_ -> Int.MaxValue)
    (1 until n).foldLeft(init) { (d, _) =>
      (for v <- 0 until n; u <- 0 until n if v != u && d(v) < Int.MaxValue yield (u, d(v) + weight(v, u)))
              .foldLeft(d) { case (acc, (u, c)) => if c < acc(u) then acc.updated(u, c) else acc }
    }

  behavior of "bestFirstWeighted with NodeIdentity.bySecond"

  it should "settle every vertex exactly once" in {
    val settled = run(new FrontierWatch)
    settled.map(_._2).sorted shouldBe (0 until n).toList
  }

  it should "settle each vertex at its shortest distance" in {
    run(new FrontierWatch).foreach { case (c, v) => withClue(s"vertex $v: ")(c shouldBe expected(v)) }
  }

  it should "settle vertices in non-decreasing order of distance" in {
    val costs = run(new FrontierWatch).map(_._1)
    costs shouldBe costs.sorted
  }

  it should "never hold more frontier entries than there are vertices" in {
    // The point of #62. Keyed on the whole pair, this complete graph's frontier grows towards
    // n(n-1)/2 entries; keyed by vertex it can never exceed n - 1, the vertices other than the start.
    val watch = new FrontierWatch
    run(watch)
    watch.largest should be <= (n - 1)
    info(s"largest frontier: ${watch.largest} entries for $n vertices and ${n * (n - 1)} arcs")
  }

  behavior of "bestFirstWeighted with NodeIdentity.bySecondDense (#72)"

  it should "settle the same vertices at the same costs, in the same order, as with bySecond" in {
    // Dense, both the queue's index and the visited set are arrays; nothing observable may change.
    run(new FrontierWatch, NodeIdentity.bySecondDense) shouldBe run(new FrontierWatch)
  }
