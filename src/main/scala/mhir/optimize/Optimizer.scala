package mhir.optimize

import com.typesafe.scalalogging.Logger
import mhir.delay.{
  Latency,
  LatencyAnalysis,
  LatencyMatcher,
  RegisterAnnotationInserter
}
import mhir.ir._
import mhir.logging.time
import mhir.optimize.cost.SimpleDelayCostModel
import mhir.optimize.{PartialEvalPass => PE}
import org.slf4j.event.Level

import scala.annotation.tailrec

/** Top-level optimizer.
  */
class Optimizer(
    simplifier: StmSimplifier,
    letStmSimplifier: LetStmSimplifier,
    fusionPass: StmFusionPass,
    fissionPass: StmFissionPass,
    delay: SimpleDelayCostModel,
    shiftRegisterShrinker: ShiftRegisterShrinker,
    latencyMatcher: LatencyMatcher,
    letStmBufShrinker: LetStmBufferShrinker,
    binOpBalancer: BinOpTreeBalancingPass,
    unusedDataRemover: UnusedDataRemover,
    registerAnnotationInserter: RegisterAnnotationInserter,
    headByParam: Map[Param, Expr],
    latencyByParam: Map[Param, Latency],
    handshake: Boolean
) {

  private implicit val logger: Logger = Logger(getClass.getName)

  def optimize(s: Expr): (Expr, Map[Param, InputDelayConcrete]) = {
    logger.trace(s"optimizing expression: $s")

    // No flag to skip this step because
    //  (1) The partial evaluator is used everywhere (including by the type
    //      checker, to check lengths!). Skipping this step would not completely
    //      disable partial evaluation, and turning off partial evaluation at
    //      the source (maybe with some kind of mutable kill switch) may break
    //      things.
    //  (2) If you don't at least partially evaluate, the code is so bad for
    //      bigger examples (e.g., 1920x1080 conv2d) that simulation fails.
    val s0 = time("initial partial evaluation", Level.DEBUG) {
      PE.partialEval(s)
    }

    val s1 = simplifier.simplify(s0)

    // NOTE: Since this runs before register annotation insertion, I don't think the fission pass
    // needs to worry much about register annotations (i.e., sbuild! vs sbuild#).
    // If I reorder the passes, that may change.
    val s2 = fissionPass.fission(s1)

    // Run this before fusion so that the fusion pass can make informed decisions about whether
    // to use sbuild! or sbuild#
    val s3 = registerAnnotationInserter.apply(s2)

    logger.debug(s"stream fusion: ${fusionPass.strategy}")
    val s4 = time("stream fusion", level = Level.DEBUG) {
      @tailrec
      def fix(s: Expr, i: Int, fuseHashIntoBang: Boolean): Expr = {
        logger.debug(s"stream fusion + letstm simplification: iteration $i")
        val fused = fusionPass.fuse(s, fuseHashIntoBang = fuseHashIntoBang)
        // Simplify in case there are some instances of LetStm which now have
        // at most one consumer
        val simpl = letStmSimplifier.simplifyAll(fused)
        val fixpoint = simpl == s
        if (fixpoint && fuseHashIntoBang) {
          logger.debug(
            s"reached fixpoint for greedy fusion after ${i + 1} iterations"
          )
          simpl
        } else if (fixpoint && !fuseHashIntoBang) {
          fix(simpl, i = i + 1, fuseHashIntoBang = true)
        } else {
          // Getting rid of the LetStm may have revealed new fusion
          // opportunities
          fix(simpl, i = i + 1, fuseHashIntoBang = fuseHashIntoBang)
        }
      }
      // When the handshake protocol is enabled, there shouldn't be any
      // instances of sbuild!.
      // Therefore, skip straight to the second round of fixpoint iteration,
      // in which fuseHashIntoBang = true
      fix(s3, i = 0, fuseHashIntoBang = this.handshake)
    }

    val s5 = {
      val s4_1 = shiftRegisterShrinker.applyRecursively(s4)
      val s4_2 = simplifier.simplify(s4_1)
      s4_2
    }

    val (s6, delayUpdates) = {
      val (s5_1, delayUpdates) = latencyMatcher.matchLatencies(
        s5,
        headByParam = headByParam,
        latencyByParam = latencyByParam
      )
      // In no_handshake mode, some new shift registers may have appeared and
      // it may be possible to merge these with existing ones
      val s5_2 = simplifier.simplify(s5_1)
      (s5_2, delayUpdates)
    }

    val s7 = unusedDataRemover.removeUnusedData(s6)

    val s8 = letStmBufShrinker.shrinkBuffers(s7)

    // I think the program is more readable like this.
    // I don't think a compiler flag is needed, since it shouldn't change the
    // generated hardware in any meaningful way.
    val s9 = time("moving LetStm up", Level.DEBUG) {
      LetStmMover.moveUp(s8)
    }

    val s10 = binOpBalancer.balance(s9)

    val delayCost = delay.rawCost(s10)
    val delayCostPercent =
      100 * (delayCost / delay.MaxCost.toDouble)
    logger.debug(
      f"final combinational delay cost: $delayCostPercent%.0f%% of maximum"
    )
    if (delayCost > delay.MaxCost) {
      logger.warn(
        f"combinational delay cost is $delayCostPercent%.0f%% of maximum."
          + " Design may not meet timing requirements."
      )
    }

    (s10, delayUpdates)
  }
}

object Optimizer {
  def apply(
      options: OptimizerOptions,
      handshake: Boolean,
      headByParam: Map[Param, Expr],
      latencyByParam: Map[Param, Latency]
  ): Optimizer = {
    val stmBuildSimplifier =
      StmBuildSimplifier(enabled = options.simplifyStmBuild)
    val letStmSimplifier = LetStmSimplifier(enabled = options.inlineLetStm)
    val simplifier = StmSimplifier(stmBuildSimplifier, letStmSimplifier)
    val loggingSimplifier = StmSimplifierWithLogging(simplifier)
    val binOpBalancer =
      BinOpTreeBalancingPass(enabled = options.balanceBinOpTrees)
    val binOpBalancerWithLogging =
      BinOpTreeBalancingPassWithLogging(binOpBalancer)
    val delayCostModel = SimpleDelayCostModel(
      targetFmaxMHz = options.targetFmaxMHz,
      madd = options.madd
    )
    val fusionPass = StmFusionPass(
      simplifier = stmBuildSimplifier,
      delayCostModel = delayCostModel,
      handshake = handshake,
      enabled = options.fuse
    )
    val fissionPass = StmFissionPassWithLogging(
      StmFissionPass(
        scheduler = StmOutputScheduler(binOpBalancer, delayCostModel),
        enabled = options.fission
      )
    )
    val shiftRegisterShrinker = ShiftRegisterShrinker(
      delayCostModel = delayCostModel,
      enabled = options.shrinkShiftRegisters,
      handshake = handshake
    )
    val latencyAnalysis = new LatencyAnalysis(handshake = handshake)
    val unusedDataRemover =
      UnusedDataRemover(enabled = options.removeUnusedData)
    val latencyMatcher = LatencyMatcher(
      latencyAnalysis,
      unusedDataRemover,
      handshake = handshake,
      enabled = options.matchLatency
    )
    val letStmBufShrinker = {
      val staticPass = if (options.staticallyShrinkLetStmBuffers) {
        Some(
          new StaticLetStmBufferShrinker(
            latencyAnalysis = latencyAnalysis,
            handshake = handshake,
            assumeThroughputsMatch = options.assumeThroughputsMatch,
            latencyByParam = latencyByParam
          )
        )
      } else {
        None
      }
      val manualPass =
        options.maxLetStmBufSize.map(mbs => new ManualLetStmBufferShrinker(mbs))
      new CombinedLetStmBufferShrinker(Seq(staticPass, manualPass).flatten)
    }
    val registerAnnotationInserter = RegisterAnnotationInserter(
      handshake = handshake,
      strategy = options.registerInsertionStrategy
    )
    new Optimizer(
      loggingSimplifier,
      letStmSimplifier,
      fusionPass,
      fissionPass,
      delayCostModel,
      shiftRegisterShrinker,
      latencyMatcher,
      letStmBufShrinker,
      binOpBalancerWithLogging,
      unusedDataRemover,
      registerAnnotationInserter,
      headByParam = headByParam,
      latencyByParam = latencyByParam,
      handshake = handshake
    )
  }
}
