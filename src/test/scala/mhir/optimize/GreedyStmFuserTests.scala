package mhir.optimize

import mhir.canonicalize._
import mhir.ir._
import mhir.optimize.cost.SimpleDelayCostModel
import mhir.sugar._
import mhir.typecheck._
import org.scalatest.funsuite.AnyFunSuite

class GreedyStmFuserTests extends AnyFunSuite {

  private val fusionPassHandshake = new GreedyStmFusionPass(
    StmBuildSimplifier(),
    delayCostModel = SimpleDelayCostModel(
      targetFmaxMHz = 480 /* TODO: does this matter? */,
      madd = false
    ),
    handshake = true
  )
  private val fusionPassNoHandshake = new GreedyStmFusionPass(
    StmBuildSimplifier(),
    delayCostModel = SimpleDelayCostModel(
      targetFmaxMHz = 480 /* TODO: does this matter? */,
      madd = false
    ),
    handshake = false
  )

  /* Map(+3) is clearly better than Map(+1) |> Map(+2).
   */
  test("ShouldFuse:Map(+1) |> Map(+2)") {
    val n = 16
    val input = Param("input")(TyStm(U8, n))
    val mapPlus = (input: Expr, k: Expr) => SimpleMap(input, x => Sum(k, x)())
    val original = mapPlus(mapPlus(input, C(1)(U8)), C(2)(U8))
    val actual = fusionPassHandshake.fuse(original, fuseHashIntoBang = true)

    // Correctness
    val exampleIn = StmLiteral((0 until n).map(C(_)(U8)): _*)().tchk()
    val originalVal =
      mhir.eval.eval(original.subPreserveType(input -> exampleIn))
    val actualVal = mhir.eval.eval(actual.subPreserveType(input -> exampleIn))
    assert(actualVal == originalVal)

    // Successful fusion
    val expected = mapPlus(input, C(3)(U8))
    assert(actual alphaEquals expected)
  }

  /* The `VecAccess` in the consumer cancels out the `VecBuild` in the
   * producer. There's no apparent drawback to fusing here.
   */
  test("ShouldFuse:Map(VecBuild(1, ...)) |> Map(VecAccess(0))") {
    val n = 8
    val original = {
      val vecStm = {
        val a = Param("a")(I16)
        StmBuild(
          n,
          Tuple()(),
          Undefined(Missing),
          VecBuild(1, U8 ::+ (_ => a))(),
          True,
          Map[Param, (Expr, Expr, Expr)](
            a -> (C(-4)(I16), Sum(C(2)(I16), a)(), Tuple()())
          ),
          Map()
        )().tchk()
      }
      val vecAccessStm = {
        val s = Param("s")(TyStm(TyVec(I16, 1), -1))
        StmBuild(
          n,
          Tuple()(),
          Undefined(Missing),
          VecAccess(StmData(s)(), 0)(),
          True,
          Map(),
          Map[Param, (Expr, Expr, Expr)](s -> (vecStm, True, Tuple()()))
        )().tchk()
      }
      vecAccessStm.lower
    }
    val actual = fusionPassHandshake.fuse(original, fuseHashIntoBang = true)

    // Correctness
    val originalVal = mhir.eval.eval(original)
    val actualVal = mhir.eval.eval(actual)
    assert(actualVal == originalVal)

    // Successful fusion
    val expected = {
      val a = Param("a")(I16)
      StmBuild(
        n,
        Tuple()(),
        Undefined(Missing),
        a,
        True,
        Map[Param, (Expr, Expr, Expr)](
          a -> (C(-4)(I16), Sum(C(2)(I16), a)(), Tuple()())
        ),
        Map()
      )().tchk()
    }
    assert(actual alphaEquals expected)
  }

  /* Test that fusion works even with multiple consumers and when the consumers
   * themselves have consumers.
   */
  test("ShouldFuse:Zip(Counter, input, Counter)") {
    val n = 7
    val input = Param("input")(TyStm(I8, n))
    val original = {
      val count = {
        val a = Param("a")(U8)
        StmBuild(
          n,
          Tuple()(),
          Undefined(Missing),
          a,
          True,
          Map[Param, (Expr, Expr, Expr)](
            a -> (C(0)(U8), Sum(C(1)(U8), a)(), Tuple()())
          ),
          Map()
        )().tchk()
      }
      val countPlusOne = {
        val s = Param("s")(TyStm(U8, -1))
        StmBuild(
          n,
          Tuple()(),
          Undefined(Missing),
          Sum(C(1)(U8), StmData(s)())(),
          True,
          Map(),
          Map[Param, (Expr, Expr, Expr)](
            s -> (count, True, Tuple()())
          )
        )().tchk()
      }
      val zip = {
        val s0 = Param("s0")(TyStm(U8, -1))
        val s1 = Param("s1")(TyStm(I8, -1))
        val s2 = Param("s2")(TyStm(U8, -1))
        StmBuild(
          n,
          Tuple()(),
          Undefined(Missing),
          Tuple(StmData(s0)(), StmData(s1)(), StmData(s2)())(),
          True,
          Map(),
          Map[Param, (Expr, Expr, Expr)](
            s0 -> (count, True, Tuple()()),
            s1 -> (input, True, Tuple()()),
            s2 -> (countPlusOne, True, Tuple()())
          )
        )().tchk()
      }
      zip.lower
    }
    val actual = fusionPassHandshake.fuse(original, fuseHashIntoBang = true)

    // Correctness
    val exampleIn = StmLiteral(
      (0 until n).map(x => -6 * (x + 1)).map(C(_)(I8)): _*
    )().tchk()
    val originalVal =
      mhir.eval.eval(original.subPreserveType(input -> exampleIn))
    val actualVal = mhir.eval.eval(actual.subPreserveType(input -> exampleIn))
    assert(actualVal == originalVal)

    // Successful fusion
    val expected = {
      val a = Param("a")(U8)
      val s = Param("s")(TyStm(I8, -1))
      StmBuild(
        n,
        Tuple()(),
        Undefined(Missing),
        Tuple(a, StmData(s)(), Sum(C(1)(U8), a)())(),
        True,
        Map[Param, (Expr, Expr, Expr)](
          a -> (C(0)(U8), Sum(C(1)(U8), a)(), Tuple()())
        ),
        Map[Param, (Expr, Expr, Expr)](
          s -> (input, True, Tuple()())
        )
      )().tchk()
    }
    assert(actual alphaEquals expected)
  }

  /* Don't put two multiplications in the same cycle because then the design
   * would probably not meet the timing requirements.
   */
  test("ShouldNotFuse:TooMuchDelay") {
    val n = 8
    val input = Param("input")(TyStm(TyVec(U16, 4), n))
    val original = {
      val s2 = {
        val s = Param("s")(TyStm(TyVec(U16, 4), -1))
        StmBuild(
          n,
          Tuple()(),
          Undefined(Missing),
          VecBuild(
            2,
            U16 ::+ (i =>
              VecAccess(StmData(s)(), C(2)(U16) * i)()
                * VecAccess(StmData(s)(), C(2)(U16) * i + C(1)(U16))()
            )
          )(),
          True,
          Map(),
          Map[Param, (Expr, Expr, Expr)](
            s -> (input, True, Tuple()())
          )
        )().tchk()
      }
      val s1 = {
        val s = Param("s")(TyStm(TyVec(U16, 2), -1))
        StmBuild(
          n,
          Tuple()(),
          Undefined(Missing),
          VecAccess(StmData(s)(), 0)() * VecAccess(StmData(s)(), 1)(),
          True,
          Map(),
          Map[Param, (Expr, Expr, Expr)](
            s -> (s2, True, Tuple()())
          )
        )().tchk()
      }
      s1.lower
    }
    val actual = fusionPassHandshake.fuse(original, fuseHashIntoBang = true)

    // Correctness
    val exampleIn = StmLiteral(
      (0 until n).map(t =>
        VecLiteral((0 until 4).map(i => C(t + i)(U16)): _*)()
      ): _*
    )().tchk()
    val originalVal =
      mhir.eval.eval(original.subPreserveType(input -> exampleIn))
    val actualVal = mhir.eval.eval(actual.subPreserveType(input -> exampleIn))
    assert(actualVal == originalVal)

    // No fusion
    assert(actual alphaEquals original)
  }

  test("StmZip!(s1.StmMap!(x => x >> 1), s2.StmMap#(x => x + 5))") {
    val s1 = Param("s1")(TyStm(U8, 8))
    val s2 = Param("s2")(TyStm(U8, 8))
    val original = {
      val mapBang = {
        val p = Param("p")(TyStm(U8, -1))
        StmBuild(
          n = 8,
          delay = C(0)(),
          initData = Undefined(Missing),
          nextData = ARShift(StmData(p)(), C(1)())(),
          valid = True,
          accumulators = Map(),
          producers = Map(
            p -> (s1, True, C(0)())
          )
        )(annotations = Set(RegisterAnnotation(false))).tchk().lower
      }
      val mapHash = {
        val p = Param("p")(TyStm(U8, -1))
        StmBuild(
          n = 8,
          delay = C(1)(),
          initData = Undefined(Missing),
          nextData = Sum(StmData(p)(), C(5)(U8))(),
          valid = True,
          accumulators = Map(),
          producers = Map(
            p -> (s2, True, C(0)())
          )
        )(annotations = Set(RegisterAnnotation(true))).tchk().lower
      }
      val zip = {
        val p1 = Param("p1")(TyStm(U8, -1))
        val p2 = Param("p2")(TyStm(U8, -1))
        StmBuild(
          n = 8,
          delay = C(0)(),
          initData = Undefined(Missing),
          nextData = Tuple(StmData(p1)(), StmData(p2)())(),
          valid = True,
          accumulators = Map(),
          producers = Map(
            p1 -> (mapBang, True, C(0)()),
            p2 -> (mapHash, True, C(0)())
          )
        )(annotations = Set(RegisterAnnotation(false))).tchk().lower
      }
      zip.asInstanceOf[StmBuild]
    }

    val fused = fusionPassNoHandshake
      .fuse(original, fuseHashIntoBang = true)
      .asInstanceOf[StmBuild]

    // Check that it still works
    val inputs = Map(
      s1 -> StmLiteral(
        (0 until 1).map(_ => Undefined(U8)),
        (0 until 8).map(_ + 10).map(C(_)(U8))
      )(Missing).tchk(),
      s2 -> StmLiteral((0 until 8).map(42 - 3 * _).map(C(_)(U8)): _*)().tchk()
    )
    val originalVal =
      mhir.eval.eval(original, handshake = false, inputs = inputs)
    val fusedVal = mhir.eval.eval(fused, handshake = false, inputs = inputs)
    assert(fusedVal == originalVal)

    // Check that the fused expression is sbuild!, rather than sbuild#
    assert(fused.registerAnnotation.contains(false))

    // Check that fusion was successful
    assert(fused.producers.size == 2)
    val actualInputs =
      fused.producers.values.map({ case (stm, _, _) => stm }).toSet
    assert(actualInputs == Set(s1, s2))
  }
}
