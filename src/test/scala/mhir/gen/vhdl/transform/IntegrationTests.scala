package mhir.gen.vhdl
package transform

import mhir.canonicalize._
import mhir.delay.RegisterAnnotationInsertionStrategy.Auto
import mhir.delay.{
  RegisterAnnotationInserter,
  RegisterAnnotationInsertionStrategy
}
import mhir.gen.vhdl.ir.{FlattenPipeline, StmBuildNode, VecWriteAccumulator}
import mhir.ir._
import mhir.sugar.{ExprLowering, StmRepeat}
import mhir.typecheck.TypeCheck
import org.scalatest.funsuite.AnyFunSuite

class IntegrationTests extends AnyFunSuite {

  private def prepare(
      e: Expr,
      handshake: Boolean = true,
      strategy: RegisterAnnotationInsertionStrategy = Auto
  ): Expr = {
    RegisterAnnotationInserter(handshake = handshake, strategy = strategy)
      .apply(e.tchk().lower)
  }

  test("StmRepeatUsesVecWriteAccumulator") {
    val options = VhdlGeneratorOptions()
    val original = {
      val p = Param("p")(TyStm(U8, 8))
      val f = this.prepare(Function(p, StmRepeat(p, C(3)())())())
      FlattenPipeline(f, options)
    }
    val transformed = ApplyTransformations(original, options)
    assert(transformed.sbuilds.exists({ case StmBuildNode(_, _, s) =>
      s.intermediates.exists({
        case (_, _: VecWriteAccumulator) => true
        case _                           => false
      })
    }))
  }
}
