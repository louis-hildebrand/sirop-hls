package mhir.gen.vhdl

import com.typesafe.scalalogging.Logger
import mhir.gen.vhdl.ir.{FlatPipeline, FlattenPipeline}
import mhir.ir._
import mhir.logging.time
import mhir.typecheck.TypeChecker
import org.slf4j.event.Level
import os.Path

/** The main class for generating VHDL from an [[mhir.ir.Expr]].
  *
  * To generate VHDL, use [[emitVhdl]].
  */
object VhdlGenerator {

  private implicit val logger: Logger = Logger(getClass.getName)

  /** Creates a VHDL design for the given expression and saves it in the given
    * directory.
    *
    * @param f
    *   the expression for which to generate VHDL.
    * @param dir
    *   the directory in which to save the design.
    */
  def emitVhdl(
      f: Expr,
      dir: Path,
      options: VhdlGeneratorOptions = VhdlGeneratorOptions()
  ): FlatPipeline = {
    this.validateExpr(f)
    val pipe0 = time("ANF conversion", Level.DEBUG) {
      FlattenPipeline(f, options)
    }
    val pipe = time("VHDL gen transformations", Level.DEBUG) {
      transform.ApplyTransformations(pipe0, options)
    }
    time("writing files", Level.DEBUG) {
      VhdlWriter.emit(pipe, dir, options)
    }
    pipe
  }

  // TODO! Delete this, since it's mostly covered by FlattenPipeline already?
  def validateExpr(e: Expr): Unit = {
    require(
      e.typ != Missing,
      "Expression must be type checked before hardware generation."
    )
    require(
      !e.hasSyntaxSugar,
      "Expression must be lowered before hardware generation."
    )
    require(
      e.freeVars.isEmpty,
      s"Cannot generate hardware for expression with free variables (${e.freeVars})."
    )
    val (inputs, stm) = e match {
      case f: Function => TypeChecker.unwrapTopLevelFunction(f)
      case e           => (Seq(), e)
    }
    for (x <- inputs) {
      require(
        x.typ.isInstanceOf[TyStm],
        s"Top-level parameter has type ${x.typ}."
          + " All top-level parameters must be streams."
      )
      val numOccurrences = stm.countFreeOccurrences(x)
      require(
        numOccurrences <= 1,
        s"Top-level parameter $x is used $numOccurrences times."
          + " No top-level parameter should be used more than once."
          + " To describe a stream with multiple consumers, consider using LetStm."
      )
    }
    checkNoAccumulatorDelays(stm)
  }

  private def checkNoAccumulatorDelays(e: Expr): Unit = {
    e match {
      case s: StmBuild =>
        for ((x, (_, _, delay)) <- s.accumulators) {
          if (delay != Tuple()()) {
            throw new IllegalArgumentException(
              s"delay for accumulator $x is $delay."
                + s" The delay should have been removed at an earlier compilation stage."
            )
          }
        }
      case e => e.children.foreach(checkNoAccumulatorDelays)
    }
  }
}
