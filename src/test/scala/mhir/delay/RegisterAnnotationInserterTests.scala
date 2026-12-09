package mhir.delay

import com.typesafe.scalalogging.Logger
import mhir.canonicalize._
import mhir.delay.RegisterAnnotationInsertionStrategy.{Always, Auto}
import mhir.ir._
import mhir.logging.LoggerStub
import mhir.sugar.{ExprLowering, SafeSum}
import mhir.typecheck._
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.event.Level

import scala.collection.JavaConverters._

class RegisterAnnotationInserterTests extends AnyFunSuite {

  private class Env(
      val handshake: Boolean,
      strategy: RegisterAnnotationInsertionStrategy
  ) {
    val loggerStub = new LoggerStub(getClass.getName)
    private val logger = Logger(loggerStub)
    val pass = new RegisterAnnotationInserter(handshake, strategy, logger)
  }

  private val n = 8
  private val count =
    StmLiteral((0 until this.n).map(_ + 42).map(C(_)(I8)): _*)().tchk()

  private def delay(s: Expr, by: Int = 1): Expr = {
    val StmLiteral(physical, logical) = s
    val TyStm(elemTyp, _) = s.typ
    StmLiteral(
      (0 until by).map(_ => Undefined(elemTyp)) ++ physical,
      logical
    )(Missing).tchk()
  }

  test("handshake:sbuild#") {
    val env = new Env(handshake = true, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        RegisterAnnotation(true),
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = Tuple()(),
        initData = Undefined(Missing),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), Tuple()())),
        producers = Map(p -> (count, True, Tuple()()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("handshake:sbuild!") {
    val env = new Env(handshake = true, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        RegisterAnnotation(false),
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = Tuple()(),
        initData = Undefined(Missing),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), Tuple()())),
        producers = Map(p -> (count, True, Tuple()()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // One warning
    val warnings = env.loggerStub.getEntries(Level.WARN).asScala
    assert(warnings.length == 1)
    assert(warnings.forall(_.level == Level.WARN))
    val warning = warnings.head
    val expectedMsg =
      s"cannot omit output register in StmFoo when the handshake protocol is enabled"
    assert(warning.msg == expectedMsg)
  }

  test("handshake:sbuild:zero-delay") {
    val env = new Env(handshake = true, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        // NOTE: no RegisterAnnotation
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = Tuple()(),
        initData = Undefined(Missing),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), Tuple()())),
        producers = Map(p -> (count, True, Tuple()()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("handshake:sbuild:nonzero-delay") {
    val env = new Env(handshake = true, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        // NOTE: no RegisterAnnotation
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = Tuple()(),
        initData = Undefined(Missing),
        nextData = Tuple(a, SafeSum(C(5)(), StmData(p)())())().tchk().lower,
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), Tuple()())),
        producers = Map(p -> (count, True, Tuple()()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("nohandshake:sbuild#") {
    val env = new Env(handshake = false, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        RegisterAnnotation(true),
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = C(1)(),
        initData = Undefined(Missing),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), C(1)())),
        producers = Map(p -> (count, True, C(0)()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("nohandshake:sbuild!") {
    val env = new Env(handshake = false, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        RegisterAnnotation(false),
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = C(1)(),
        initData = Undefined(Missing),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), C(1)())),
        producers = Map(p -> (count, True, C(0)()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(false))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("nohandshake:sbuild:zero-delay:always") {
    val env = new Env(handshake = false, Always)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        // NOTE: no RegisterAnnotation provided
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = C(1)(),
        initData = Undefined(Missing),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), C(1)())),
        producers = Map(p -> (count, True, C(0)()))
      )(annotations = annotations).tchk().asInstanceOf[StmBuild]
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(
      original.annotate(RegisterAnnotation(true)),
      handshake = env.handshake
    )
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("nohandshake:sbuild:zero-delay:auto") {
    val env = new Env(handshake = false, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        // NOTE: no RegisterAnnotation provided
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = C(1)(),
        initData = Undefined(Missing),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), C(1)())),
        producers = Map(p -> (count, True, C(0)()))
      )(annotations = annotations).tchk().asInstanceOf[StmBuild]
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(
      original.annotate(RegisterAnnotation(true)),
      handshake = env.handshake
    )
    val actualVal = delay(mhir.eval.eval(actual, handshake = env.handshake))
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(false))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("nohandshake:sbuild:zero-delay:invalid-latency-0") {
    val env = new Env(handshake = false, Auto)
    val original = {
      val a = Param("a")(U8)
      val annotations = Set[StmBuildAnnotation](
        // NOTE: no RegisterAnnotation provided
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        // The delay annotation makes it illegal to omit the output register
        delay = C(0)(),
        initData = C(42)(U8),
        nextData = a,
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), C(1)())),
        producers = Map()
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("nohandshake:sbuild:zero-delay:invalid-latency-1") {
    val env = new Env(handshake = false, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        // NOTE: no RegisterAnnotation provided
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        // The delay annotation makes it illegal to omit the output register
        delay = C(10)(),
        initData = Tuple(C(10)(U8), C(11)(I8))(),
        nextData = Tuple(a, StmData(p)())(),
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), C(11)())),
        producers = Map(p -> (count, True, C(10)()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }

  test("nohandshake:sbuild:nonzero-delay") {
    val env = new Env(handshake = false, Auto)
    val original = {
      val a = Param("a")(U8)
      val p = Param("p")(count.typ)
      val annotations = Set[StmBuildAnnotation](
        // NOTE: no RegisterAnnotation provided
        NameAnnotation("StmFoo")
      )
      StmBuild(
        n = this.n,
        delay = C(1)(),
        initData = Undefined(Missing),
        nextData = Tuple(a, SafeSum(C(5)(), StmData(p)())())().tchk().lower,
        valid = True,
        accumulators = Map(a -> (C(0)(U8), Sum(C(1)(U8), a)(), C(1)())),
        producers = Map(p -> (count, True, C(0)()))
      )(annotations = annotations).tchk()
    }

    val actual = env.pass.apply(original)

    // Correct behaviour
    val expectedVal = mhir.eval.eval(original, handshake = env.handshake)
    val actualVal = mhir.eval.eval(actual, handshake = env.handshake)
    assert(actualVal == expectedVal)

    // Correct choice of annotation
    val actualAnnotation = actual.asInstanceOf[StmBuild].registerAnnotation
    assert(actualAnnotation.contains(true))

    // No warnings
    assert(env.loggerStub.getEntries(Level.WARN).isEmpty)
  }
}
