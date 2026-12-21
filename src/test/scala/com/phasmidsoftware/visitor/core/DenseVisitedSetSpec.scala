package com.phasmidsoftware.visitor.core

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{Callable, Executors, TimeUnit}

/**
  * [[VisitedSet.keyed]] given a [[DenseNodeIdentity]] returns an array of generation stamps
  * shared by every version (#72). Like [[IndexedPrioQueuePersistenceSpec]], most of this goes back
  * to older versions, which a traversal never does, because that is where sharing could go wrong.
  */
class DenseVisitedSetSpec extends AnyFlatSpec with Matchers:

  private val empty: VisitedSet[Int] = VisitedSet.keyed(NodeIdentity.dense)

  private def of(ns: Int*): VisitedSet[Int] = ns.foldLeft(empty)(_.markVisited(_))

  behavior of "VisitedSet.keyed"

  it should "choose the stamped array for a dense identity, and the hash set otherwise" in:
    empty shouldBe a[DenseVisitedSet[?]]
    VisitedSet.keyed(NodeIdentity.element[Int]) shouldBe a[KeyedVisitedSet[?]]

  behavior of "a dense visited set"

  it should "see what it has marked, and nothing else" in:
    val s = of(3, 0, 40)
    (0 to 50).filter(s.isVisited) shouldBe Seq(0, 3, 40)

  it should "key a (cost, vertex) element on its vertex" in:
    val s = VisitedSet.keyed(NodeIdentity.bySecondDense[Double]).markVisited((2.5, 7))
    s.isVisited((99.0, 7)) shouldBe true
    s.isVisited((2.5, 6)) shouldBe false

  it should "return itself for a node already visited" in:
    val s = of(1, 2)
    (s.markVisited(2) eq s) shouldBe true

  it should "fail on a negative number, as documented" in:
    an[ArrayIndexOutOfBoundsException] should be thrownBy empty.markVisited(-1)

  behavior of "an older version"

  it should "not see what its successors marked, even after the array has grown" in:
    val s = of(1)
    val t = (2 to 1000).foldLeft(s)(_.markVisited(_))
    t.isVisited(1000) shouldBe true
    s.isVisited(1) shouldBe true
    s.isVisited(2) shouldBe false
    s.isVisited(1000) shouldBe false

  it should "branch: two different marks on one version give two independent sets" in:
    val s = of(1, 2)
    val a = s.markVisited(3)
    val b = s.markVisited(4)
    (a.isVisited(3), a.isVisited(4)) shouldBe(true, false)
    (b.isVisited(3), b.isVisited(4)) shouldBe(false, true)
    (s.isVisited(3), s.isVisited(4)) shouldBe(false, false)
    a.markVisited(5).isVisited(4) shouldBe false
    b.markVisited(5).isVisited(3) shouldBe false

  behavior of "every version, against a reference model"

  it should "agree with an immutable Set over random marks on random versions" in:
    val random = new scala.util.Random(72)
    val pool = scala.collection.mutable.ArrayBuffer((empty, Set.empty[Int]))
    for _ <- 1 to 3000 do
      val i = if random.nextInt(4) == 0 then random.nextInt(pool.size) else pool.size - 1
      val (s, m) = pool(i)
      val probe = random.nextInt(200)
      s.isVisited(probe) shouldBe m.contains(probe)
      val n = random.nextInt(200)
      pool += ((s.markVisited(n), m + n))
    for (s, m) <- random.shuffle(pool.toList).take(300) do
      (0 until 200).filter(s.isVisited).toSet shouldBe m

  behavior of "versions of one set used from several threads"

  it should "give each thread its own set's contents while others mark" in:
    val base = of(0 until 100 *)
    val pool = Executors.newFixedThreadPool(8)
    try
      val futures = (0 until 8).map { k =>
        pool.submit(new Callable[Boolean]:
          def call(): Boolean =
            // Each thread marks from the shared base, so all but one of them branch, while reading
            // base itself, which must never change.
            val mine = (1000 * (k + 1) until 1000 * (k + 1) + 500).foldLeft(base)(_.markVisited(_))
            (0 until 100).forall(base.isVisited) && !base.isVisited(1000 * (k + 1)) &&
                    (1000 * (k + 1) until 1000 * (k + 1) + 500).forall(mine.isVisited) &&
                    (0 until 8).filter(_ != k).forall(j => !mine.isVisited(1000 * (j + 1))))
      }
      futures.map(_.get(60, TimeUnit.SECONDS)) shouldBe Vector.fill(8)(true)
    finally pool.shutdown()
