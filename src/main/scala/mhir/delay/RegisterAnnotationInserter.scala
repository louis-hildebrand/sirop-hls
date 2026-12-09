package mhir.delay

import com.typesafe.scalalogging.Logger
import mhir.ir._
import mhir.typecheck._
import mhir.canonicalize._
import mhir.optimize.cost.SimpleDelayCostModel
import mhir.sugar.{ExprLowering, SafeDiff, SafeSum}

/** Register annotation insertion is the process for replacing each `sbuild`
  * with either `sbuild#` (i.e., a component with an output register) or
  * `sbuild!` (i.e., a component with no output register).
  */
class RegisterAnnotationInserter(
    handshake: Boolean,
    strategy: RegisterAnnotationInsertionStrategy,
    implicit val logger: Logger
) {

  def apply(e: Expr): Expr = {
    val result = e match {
      case s: StmBuild =>
        val oldRegisterAnnotation = s.registerAnnotation
        val (newRegisterAnnotation, newOutDelay) =
          (oldRegisterAnnotation, this.handshake, this.strategy) match {
            case (Some(false), true, _) =>
              val name = s.nameAnnotation.getOrElse("sbuild!")
              logger.warn(
                s"cannot omit output register in $name when the handshake protocol is enabled"
              )
              val newDelayAnnotation = s.delay.updateDelayIfPresent { delay =>
                SafeSum(delay, C(1)())().tchk().lower
              }
              (RegisterAnnotation(true), newDelayAnnotation)
            case (Some(true) | None, true, _) =>
              (RegisterAnnotation(true), s.delay)
            case (Some(b), false, _) =>
              (RegisterAnnotation(b), s.delay)
            case (None, false, RegisterAnnotationInsertionStrategy.Always) =>
              (RegisterAnnotation(true), s.delay)
            case (None, false, RegisterAnnotationInsertionStrategy.Auto) =>
              val costModel =
                SimpleDelayCostModel(1000 /*don't care*/, madd = false)
              if (canOmitRegister(s) && costModel.rawCost(s.nextData) == 0) {
                val newDelayAnnotation = s.delay.updateDelayIfPresent { delay =>
                  SafeDiff(delay, C(1)())().tchk().lower
                }
                (RegisterAnnotation(false), newDelayAnnotation)
              } else {
                (RegisterAnnotation(true), s.delay)
              }
          }
        val newAnnotations = s.annotations
          .filterNot(_.isInstanceOf[RegisterAnnotation])
          .+(newRegisterAnnotation)
        StmBuild(
          n = s.n,
          delay = newOutDelay,
          initData = s.initData,
          nextData = s.nextData,
          valid = s.valid,
          accumulators = s.accumulators,
          producers = s.producers.map({ case (x, (stm, ready, delay)) =>
            x -> (this.apply(stm), ready, delay)
          })
        )(annotations = newAnnotations).tchk()
      case LetStm(bufSize, x, in, out) =>
        LetStm(bufSize, x, this.apply(in), this.apply(out))().tchk()
      case Function(x, body) =>
        Function(x, this.apply(body))().tchk()
      case e =>
        assert(!e.contains(classOf[StmBuild]))
        e
    }
    assert(
      result.typ == e.typ,
      s"register annotation insertion should preserve the type (which was ${e.typ} but is now ${result.typ})"
    )
    result
  }

  private def canOmitRegister(s: StmBuild): Boolean = {
    val lowestProducerDelayAnnotation = if (s.producers.isEmpty) {
      Some(0L)
    } else {
      s.producers.foldLeft[Option[Long]](Some(Long.MaxValue))({
        case (None, _) => None
        case (Some(acc), (_, (_, _, delay))) =>
          delay match {
            case IntCst(d) => Some(math.min(acc, d))
            case _         => None
          }
      })
    }
    val outputDelayAnnotation = s.delay match {
      case IntCst(d) => Some(d)
      case _         => None
    }
    lowestProducerDelayAnnotation
      .zip(outputDelayAnnotation)
      .map({ case (pDelay, oDelay) => oDelay > pDelay })
      .headOption
      .getOrElse(false)
  }
}

object RegisterAnnotationInserter {

  def apply(
      handshake: Boolean,
      strategy: RegisterAnnotationInsertionStrategy
  ): RegisterAnnotationInserter = {
    val scalaLogger = Logger(classOf[RegisterAnnotationInserter].getName)
    new RegisterAnnotationInserter(handshake, strategy, scalaLogger)
  }
}
