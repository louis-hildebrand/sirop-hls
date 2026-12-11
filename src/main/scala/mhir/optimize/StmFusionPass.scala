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

  def fuse(stm: Expr, fuseHashIntoBang: Boolean): Expr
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

  override def fuse(stm: Expr, fuseHashIntoBang: Boolean): Expr = {
    require(stm.hasType)
    val result = stm match {
      case s: StmBuild =>
        val candidates = s.producers
          .collect({ case (x, (_: StmBuild, _, _)) => x })
        val withFusedProducers = s
          .mapProducers({ case (_, (s, ready, delay)) =>
            (fuse(s, fuseHashIntoBang = fuseHashIntoBang), ready, delay)
          })
          .tchk()
          .asInstanceOf[StmBuild]
        candidates.foldLeft(withFusedProducers)({ case (original, x) =>
          this.fuse(original, x, fuseHashIntoBang = fuseHashIntoBang)
        })
      case LetStm(_, x, in, out) =>
        // Fusion may change the latency along the different branches, so reset
        // the buffer size to the worst-case value
        val TyStm(_, inLen) = in.typ
        val fusedIn = fuse(in, fuseHashIntoBang = fuseHashIntoBang)
        val fusedOut = fuse(out, fuseHashIntoBang = fuseHashIntoBang)
        LetStm(inLen, x, fusedIn, fusedOut)()
      case e => e.map(fuse(_, fuseHashIntoBang = fuseHashIntoBang))
    }
    val checkedResult = result.tchk()
    assert(
      checkedResult.typ ~= stm.typ,
      "greedy fusion should preserve the type"
    )
    checkedResult
  }

  private def fuse(
      original: StmBuild,
      x: Param,
      fuseHashIntoBang: Boolean
  ): StmBuild = {
    // TODO! I might need to run register annotation insertion before fusion for this
    //       to work.
    val (producer: StmBuild, _, _) = original.producers(x)
    val hashIntoBang = producer.registerAnnotation.contains(true) &&
      original.registerAnnotation.contains(false)
    if (hashIntoBang && !fuseHashIntoBang) {
      return original
    }
    val consumer = {
      // Suppose we have an expression like StmZip!(s1.StmMap#(f), s2.StmMap!(g)).
      // Suppose we're fusing StmMap# into StmZip!.
      // Then a straightforward application of fusion would result in an expression like
      //     StmMap2#(s1, s2.StmMap!(g), x => y => (f(x), y))
      // But here, in StmMap2#, there's an output register for both f(x) and y.
      // It may be preferable to add a register for just s1.StmMap#(f) without delaying
      // s2.StmMap!(g).
      // This has the following potential benefits:
      //   * It would save one cycle of latency, if s2 has higher latency than s1.
      //   * It would save some flip-flops, if the bitwidth of (f(x), y) is greater than
      //     the bitwidth of f(x).
      // TODO! Maybe I should be a bit more careful in deciding whether fusion is beneficial
      val producerHasHigherBitwidth = PartialEvalPass
        .isGreater(
          producer.nextData.typ.bitwidth,
          original.nextData.typ.bitwidth
        )()
        // If unsure, just go ahead and fuse the normal way; don't introduce any new
        // accumulators
        .getOrElse(true)
      val shouldDelayProducer = hashIntoBang &&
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
    }
    val fusedUnsimplified =
      consumer.fuseWith(x, handshake = this.handshake)
    val fused = simplifier.simplify(fusedUnsimplified, skipConst = true)()
    val oldDelay = delayCostModel.cost(original)
    val newDelay = delayCostModel.cost(fused)
    val keep = newDelay <= oldDelay
    if (keep) fused else original
  }
}

case class StmSourceFusionPass(
    simplifier: StmBuildSimplifier,
    handshake: Boolean
) extends StmFusionPass {

  override def strategy: String = "only internal streams sources"

  override def fuse(stm: Expr, fuseHashIntoBang: Boolean): Expr = {
    stm.requireType("fusion")
    val result = stm match {
      case s: StmBuild =>
        val withFusedProducers = s
          .mapProducers({ case (_, (s, ready, delay)) =>
            (fuse(s, fuseHashIntoBang = fuseHashIntoBang), ready, delay)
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
        val newIn = this.fuse(in, fuseHashIntoBang = fuseHashIntoBang)
        if (isSource(newIn)) {
          this.fuse(
            out.subPreserveType(x -> newIn),
            fuseHashIntoBang = fuseHashIntoBang
          )
        } else {
          val newOut = this.fuse(out, fuseHashIntoBang = fuseHashIntoBang)
          // Fusion may change the latency along the different branches, so reset
          // the buffer size to the worst-case value
          val TyStm(_, inLen) = in.typ
          LetStm(inLen, x, newIn, newOut)()
        }
      case e => e.map(fuse(_, fuseHashIntoBang = fuseHashIntoBang))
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

  override def fuse(stm: Expr, fuseHashIntoBang: Boolean): Expr = stm
}
