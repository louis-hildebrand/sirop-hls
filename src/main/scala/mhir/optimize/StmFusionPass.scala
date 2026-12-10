package mhir.optimize

import mhir.canonicalize._
import mhir.ir._
import mhir.optimize.StreamFuser.StmBuildFusion
import mhir.optimize.cost.SimpleDelayCostModel
import mhir.typecheck.TypeCheck

/** Stream fusion combines producer and consumer into a single
  * [[mhir.ir.StmBuild]].
  *
  * This eliminates the overhead from the handshake interface and may reveal
  * further optimization opportunities. It may increase combinational delay,
  * which is why a cost model is needed to decide when to apply fusion.
  */
trait StmFusionPass {

  /** Brief, user-readable summary of the fusion strategy.
    */
  def strategy: String

  def fuse(stm: Expr): Expr
}

object StmFusionPass {
  def apply(
      simplifier: StmBuildSimplifier,
      delayCostModel: SimpleDelayCostModel,
      handshake: Boolean,
      enabled: Boolean = true
  ): StmFusionPass = {
    if (enabled)
      new GreedyStmFusionPass(simplifier, delayCostModel, handshake = handshake)
    else if (!handshake) StmSourceFusionPass(simplifier, handshake = handshake)
    else DisabledStmFusionPass
  }
}

class GreedyStmFusionPass(
    simplifier: StmBuildSimplifier,
    delayCostModel: SimpleDelayCostModel,
    handshake: Boolean
) extends StmFusionPass {

  override def strategy: String = "greedy"

  override def fuse(stm: Expr): Expr = {
    require(stm.hasType)
    val result = stm match {
      case s: StmBuild =>
        val candidates = s.producers
          .collect({ case (x, (_: StmBuild, _, _)) => x })
        val withFusedProducers = s
          .mapProducers({ case (_, (s, ready, delay)) =>
            (fuse(s), ready, delay)
          })
          .tchk()
          .asInstanceOf[StmBuild]
        candidates.foldLeft(withFusedProducers)({ case (original, x) =>
          // Suppose we have an expression like StmZip!(s1.StmMap#(f), s2.StmMap!(g)).
          // Suppose we're fusing both StmMap calls into StmZip.
          // Then we have two options:
          //   1. StmMap2#(s1, s2, x => y => (f(x), g(y)))
          //   2. add an accumulator to delay only the output of s2.StmMap#(f)
          // Option (2) is better; we use fewer flip-flops and possibly have better latency
          // (if s1 has higher latency than s2).
          // TODO! I might need to run register annotation insertion before fusion for this
          //       to work.
          val consumer = original.producers.get(x) match {
            case Some((producer: StmBuild, _, _)) =>
              val producerHasHigherBitwidth = PartialEvalPass
                .isGreater(
                  producer.nextData.typ.bitwidth,
                  original.nextData.typ.bitwidth
                )()
                // If unsure, just go ahead and fuse the normal way; don't introduce any new
                // accumulators
                .getOrElse(true)
              val shouldDelayProducer =
                producer.registerAnnotation.contains(true) &&
                  original.registerAnnotation.contains(false) &&
                  original.nextData.contains(StmData(x)()) &&
                  // Delaying the stream ends up being pretty gross when the handshake protocol
                  // is enabled
                  !this.handshake &&
                  !producerHasHigherBitwidth
              if (shouldDelayProducer) {
                val newProducer = StreamFuser
                  .addOutputRegisters(producer, handshake = this.handshake)
                val newProducers = original.producers.map({
                  case (y, (_, ready, delay)) if y == x =>
                    y -> (newProducer, ready, delay)
                  case p => p
                })
                original.copy(producers = newProducers)(
                  typ = original.typ,
                  annotations = original.annotations
                )
              } else {
                original
              }
            case _ => original
          }
          val fusedUnsimplified =
            consumer.fuseWith(x, handshake = this.handshake)
          // TODO!
          val fused = simplifier.simplify(fusedUnsimplified, skipConst = true)()
          val oldDelay = delayCostModel.cost(original)
          val newDelay = delayCostModel.cost(fused)
          val keep = newDelay <= oldDelay
          if (keep) fused else original
        })
      case LetStm(_, x, in, out) =>
        // Fusion may change the latency along the different branches, so reset
        // the buffer size to the worst-case value
        val TyStm(_, inLen) = in.typ
        LetStm(inLen, x, fuse(in), fuse(out))()
      case e => e.map(fuse)
    }
    val checkedResult = result.tchk()
    assert(
      checkedResult.typ ~= stm.typ,
      "greedy fusion should preserve the type"
    )
    checkedResult
  }
}

case class StmSourceFusionPass(
    simplifier: StmBuildSimplifier,
    handshake: Boolean
) extends StmFusionPass {

  override def strategy: String = "only internal streams sources"

  override def fuse(stm: Expr): Expr = {
    stm.requireType("fusion")
    val result = stm match {
      case s: StmBuild =>
        val withFusedProducers = s
          .mapProducers({ case (_, (s, ready, delay)) =>
            (fuse(s), ready, delay)
          })
          .tchk()
          .asInstanceOf[StmBuild]
        val toFuseWith = withFusedProducers.producers
          .collect({ case (x, (stm, _, _)) if isSource(stm) => x })
        toFuseWith.foldLeft(withFusedProducers)({ case (acc, x) =>
          simplifier.simplify(
            acc.fuseWith(x, handshake = this.handshake),
            skipConst = true
          )()
        })
      case LetStm(_, x, in, out) =>
        val newIn = this.fuse(in)
        if (isSource(newIn)) {
          this.fuse(out.subPreserveType(x -> newIn))
        } else {
          val newOut = this.fuse(out)
          // Fusion may change the latency along the different branches, so reset
          // the buffer size to the worst-case value
          val TyStm(_, inLen) = in.typ
          LetStm(inLen, x, newIn, newOut)()
        }
      case e => e.map(fuse)
    }
    val checkedResult = result.tchk()
    assert(checkedResult.typ ~= stm.typ, "fusion should preserve the type")
    checkedResult
  }

  private def isSource(e: Expr): Boolean = {
    e match {
      case s: StmBuild => s.producers.isEmpty
      case _           => false
    }
  }
}

object DisabledStmFusionPass extends StmFusionPass {

  override def strategy: String = "disabled"

  override def fuse(stm: Expr): Expr = stm
}
