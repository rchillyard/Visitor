package com.phasmidsoftware.visitor.core

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{Callable, Executors, TimeUnit}
import scala.annotation.tailrec

/**
  * [[IndexedPrioQueue]] is immutable from the outside and mutable inside (#67): every queue value
  * descended from one `empty` shares a single mutable heap, and each value is a [[HeapVersion]]
  * of it. These tests are about the outside staying immutable — that an old queue value is still
  * the queue it was, whatever has been done to its successors since.
  *
  * [[IndexedPrioQueueSpec]] covers the queue's behaviour with each value used once, which is how a
  * traversal uses it and the case in which rerooting never happens. Everything here deliberately
  * goes back to an older value, which is the case in which it does.
  */
class IndexedPrioQueuePersistenceSpec extends AnyFlatSpec with Matchers:

  private given NodeIdentity[Int] = NodeIdentity.element

  /** Drain a queue into a list, head first. */
  private def drain[T](q: IndexedPrioQueue[T]): List[T] =
    @tailrec
    def loop(q: IndexedPrioQueue[T], acc: List[T]): List[T] =
      if q.isEmpty then acc.reverse
      else
        val (t, rest) = q.take
        loop(rest, t :: acc)
    loop(q, Nil)

  private def of(xs: Int*): IndexedPrioQueue[Int] = xs.foldLeft(IndexedPrioQueue.empty[Int])(_.offer(_))

  behavior of "an older queue value"

  it should "be unchanged after its successor is taken from" in:
    val q = of(3, 1, 2)
    val (a, q2) = q.take
    a shouldBe 1
    q2.size shouldBe 2
    q.size shouldBe 3
    q.head shouldBe 1
    q.take._1 shouldBe 1

  it should "be unchanged after its successor is drained, and drain to the same thing itself" in:
    val q = of(5, 3, 8, 1, 9, 2)
    drain(q) shouldBe List(1, 2, 3, 5, 8, 9)
    drain(q) shouldBe List(1, 2, 3, 5, 8, 9)
    q.size shouldBe 6

  it should "keep its own contains, though a successor has taken the element" in:
    val q = of(4, 7)
    val (_, q2) = q.take
    q2.contains(4) shouldBe false
    q.contains(4) shouldBe true
    q2.contains(4) shouldBe false

  it should "still be usable when it is many thousands of operations old" in:
    // Rerooting is iterative: a recursive walk back along this chain would overflow the stack.
    val first = of(1)
    val last = (2 to 100_000).foldLeft(first)(_.offer(_))
    last.size shouldBe 100_000
    first.size shouldBe 1
    first.head shouldBe 1
    last.size shouldBe 100_000
    last.head shouldBe 1

  behavior of "a queue value used twice"

  it should "branch: two different offers to one queue give two independent queues" in:
    val q = of(5, 3)
    val withLow = q.offer(1)
    val withHigh = q.offer(9)
    drain(withLow) shouldBe List(1, 3, 5)
    drain(withHigh) shouldBe List(3, 5, 9)
    drain(q) shouldBe List(3, 5)

  it should "branch on take as well as on offer" in:
    val q = of(2, 4, 6)
    val (x, a) = q.take
    val (y, b) = q.take
    x shouldBe 2
    y shouldBe 2
    drain(a.offer(1)) shouldBe List(1, 4, 6)
    drain(b.offer(5)) shouldBe List(4, 5, 6)

  it should "return itself for an offer that changes nothing" in:
    val q = of(3)
    (q.offer(3) eq q) shouldBe true
    val keyed = IndexedPrioQueue.empty[(Int, String)](using Ordering.by[(Int, String), Int](_._1), NodeIdentity.bySecond).offer((2, "a"))
    (keyed.offer((5, "a")) eq keyed) shouldBe true

  behavior of "every version, against a reference model"

  it should "agree with an immutable model over random operations on random versions" in:
    checkAgainstModel(Vector.tabulate(40)(i => s"v$i"), NodeIdentity.bySecond)

  it should "agree with the model too when the identity is dense, so the index is an array (#72)" in:
    // Numbers up to 99 against an initial array of 16, so the index grows while versions are live.
    checkAgainstModel(Vector.tabulate(40)(i => i * 99 / 39), NodeIdentity.bySecondDense)

  /**
    * A pool of (queue, model) pairs. Each step picks a version from anywhere in the pool -- often
    * the newest, sometimes one far back -- applies a random operation, and adds the result to the
    * pool. The model is the queue's specification as a plain immutable map from vertex to its
    * queued cost, so it is persistent by construction.
    */
  private def checkAgainstModel[V: Ordering](vertices: Vector[V], identity: NodeIdentity[(Int, V)]): Unit =
    given NodeIdentity[(Int, V)] = identity
    given Ordering[(Int, V)] = Ordering.Tuple2[Int, V]
    type Model = Map[V, Int]

    def modelTake(m: Model): ((Int, V), Model) =
      val (c, v) = m.toList.map(_.swap).min
      ((c, v), m - v)

    def modelOffer(m: Model, c: Int, v: V): Model =
      m.get(v) match
        case Some(old) if old <= c => m
        case _ => m.updated(v, c)

    val random = new scala.util.Random(67)
    val pool = scala.collection.mutable.ArrayBuffer((IndexedPrioQueue.empty[(Int, V)], Map.empty: Model))
    for _ <- 1 to 3000 do
      val i = if random.nextInt(4) == 0 then random.nextInt(pool.size) else pool.size - 1
      val (q, m) = pool(i)
      q.size shouldBe m.size
      q.consistent shouldBe true
      val v = vertices(random.nextInt(vertices.size))
      q.contains((0, v)) shouldBe m.contains(v)
      if m.nonEmpty && random.nextInt(3) == 0 then
        val (t, q2) = q.take
        val (expected, m2) = modelTake(m)
        t shouldBe expected
        pool += ((q2, m2))
      else
        val c = random.nextInt(50)
        pool += ((q.offer((c, v)), modelOffer(m, c, v)))

    // Finally every version, in an order unrelated to how they were made, must still be exactly
    // the queue its model says.
    for (q, m) <- random.shuffle(pool.toList).take(300) do
      drain(q) shouldBe Iterator.unfold(m)(m => Option.when(m.nonEmpty)(modelTake(m))).toList

  behavior of "versions of one queue used from several threads"

  it should "give each thread its own queue's contents" in:
    // Rerooting writes to state shared by every version, even to answer a read, so without the
    // lock two threads using different versions would corrupt each other's view.
    val base = of(1 to 200 *)
    val versions = Vector.tabulate(8)(k => base.offer(-k - 1))
    val pool = Executors.newFixedThreadPool(8)
    try
      val futures = versions.zipWithIndex.map { (q, k) =>
        pool.submit(new Callable[Boolean]:
          def call(): Boolean = (1 to 20).forall(_ => drain(q) == (-k - 1) :: (1 to 200).toList))
      }
      futures.map(_.get(60, TimeUnit.SECONDS)) shouldBe Vector.fill(8)(true)
    finally pool.shutdown()
