package mhir.optimize

import mhir.canonicalize._
import mhir.ir._
import mhir.sugar.{ExprLowering, SafeProd, SafeSum}
import mhir.typecheck._

/** The stream fusion transformation.
  *
  * Stream fusion combines a consumer stream with its statically-known
  * producers, which eliminates the handshake protocol overhead and may reveal
  * more optimization opportunities.
  *
  * @example
  *   To fuse with a specific input in [[StmBuild]], use the extension method
  *   [[StreamFuser.StmBuildFusion.fuseWith]]. The implicit class
  *   [[StreamFuser.StmBuildFusion]] must be in scope.
  *
  * {{{
  *   import mhir.ir.StreamFuser.StmBuildFusion
  *   stm.fuseWith(x)
  * }}}
  */
object StreamFuser {

  implicit class StmBuildFusion(consumer: StmBuild) {

    def fuseWithUnique(handshake: Boolean): StmBuild = {
      require(
        this.consumer.producers.size == 1,
        s"fuseWithUnique expected to find 1 producer, but found ${this.consumer.producers.size}"
      )
      val (x, _) = this.consumer.producers.head
      this.fuseWith(x, handshake = handshake)
    }

    /** Fuse a <code>StmBuild</code> with the input stream represented by
      * variable <code>x</code> (which must be one of the accumulator variables
      * in the stream).
      */
    def fuseWith(x: Param, handshake: Boolean): StmBuild = {
      require(
        consumer.hasType,
        "Expression must have been type checked before fusion."
          + s" (Found expression $consumer)"
      )
      require(
        !consumer.hasSyntaxSugar,
        "Expression must be lowered before fusion."
          + s" (Found expression $consumer)"
      )
      val fused = consumer.producers.get(x) match {
        case Some((e: StmBuild, _, xDelay)) =>
          val producer = {
            val namesClash =
              e.namesDefinedHere.intersect(consumer.namesDefinedHere).nonEmpty
            val s1 = if (namesClash) e.renameVars else e
            val consumerBitwidth = consumer.nextData.typ.bitwidth
            val producerBitwidth = s1.nextData.typ.bitwidth
            val shouldAddOutReg = (
              // Need to be careful if the valid expression uses sdata; we need
              // to make sure we don't end up using sdata in the ready expression
              // somewhere
              s1.valid.contains(classOf[StmData])
              // ||
              //  (consumer.registerAnnotation.contains(false) &&
              //    s1.registerAnnotation.contains(true) &&
              //    consumer.nextData.contains(StmData(x)()) &&
              //    PE.isSmaller(producerBitwidth, consumerBitwidth)()
              //      .getOrElse(false))
            )
            val s2 = if (shouldAddOutReg) {
              addOutputRegisters(s1, handshake = handshake)
            } else {
              s1
            }
            s2
          }
          val newRegisterAnnotation =
            combineRegisterAnnotations(producer, consumer)
          // Update the delay annotations in the consumer so they're all
          // relative to the producer's epoch.
          //
          // In absolute terms, each delay really represents an absolute time
          //   epoch + delay
          // and
          //     consumerEpoch + delay
          //   = producerEpoch + consumerEpoch - producerEpoch + delay
          // so we need to add consumerEpoch - producerDelay to each delay
          // annotation in the consumer.
          //
          // We may need to remove the output register in the producer.
          // Let r = 0 if the producer is sbuild! (i.e., no output register).
          // Let r = 1 otherwise (i.e., sbuild# or sbuild).
          //
          // Then (by the latency matching equation):
          //     producerEpoch + producerDelay - r = consumerEpoch + xDelay
          // ==> consumerEpoch - producerEpoch = producerDelay - r - xDelay
          // Example:
          //   if   producerDelay = 1 and xDelay = 0 (common case)
          //   then consumerEpoch - producerEpoch = 0
          val deltaDelay = (producer.delay.typ, xDelay.typ) match {
            case (_: TyAnyInt, _: TyAnyInt) =>
              val r = producer.registerAnnotation match {
                case Some(false)       => 0
                case Some(true) | None => 1
              }
              // Furthermore, if we're re-enabling the output register in the
              // consumer (i.e., switching from sbuild! to sbuild#), the delay
              // needs to increase by one additional cycle
              Some(
                SafeSum(
                  producer.delay,
                  SafeProd(C(-1)(), xDelay)(),
                  C(-r)()
                )().tchk().lower
              )
            case (t1, t2) =>
              assert(
                t1.isInstanceOf[TyTuple] || t1.isInstanceOf[TyAnyInt],
                s"wrong type for delay: $t1"
              )
              assert(
                t2.isInstanceOf[TyTuple] || t2.isInstanceOf[TyAnyInt],
                s"wrong type for delay: $t2"
              )
              None
          }
          val consumerDeltaDelay = consumer.registerAnnotation match {
            case Some(false) =>
              newRegisterAnnotation match {
                case None | Some(RegisterAnnotation(true)) =>
                  deltaDelay.map(deltaDelay =>
                    SafeSum(deltaDelay, C(1)())().tchk().lower
                  )
                case Some(RegisterAnnotation(false)) => deltaDelay
              }
            case _ => deltaDelay
          }
          val updateDelayBy = (e: Expr, delta: Option[Expr]) =>
            delta match {
              case None => e
              case Some(delta) =>
                e.updateDelayIfPresent { delay =>
                  SafeSum(delay, delta)().tchk().lower
                }
            }
          val (_, consumerReady, _) = consumer.producers(x)
          // IN CONSUMER
          // | consumer ready | producer valid | result                     |
          // | false          | false          | step: data is not needed   |
          // | false          | true           | step: data is not needed   |
          // | true           | false          | no step: need to wait      |
          // | true           | true           | step: successful handshake |
          val consumerCanStep = !consumerReady || producer.valid
          // IN PRODUCER
          // | consumer ready | producer valid | result                        |
          // | false          | false          | no step: may get stuck*       |
          // | false          | true           | no step: need to wait         |
          // | true           | false          | step: current data is invalid |
          // | true           | true           | step: successful handshake    |
          //
          // * Consider StmConcat where the first input is not always valid.
          // Suppose we switch to reading the second input, but the valid expression of the first input evaluates to false.
          // Then we'll try reading from the first input's producers.
          // But these may be empty, so we may get stuck.
          val producerCanStep = consumerReady
          val newData = {
            // CASE 1: Consumer is ready (i.e., reading from producer).
            //         It doesn't matter whether the producer yielded a valid value:
            //         if it did then fine, if it did not then `valid` will be False
            //         and therefore the `data` doesn't matter.
            // CASE 2: Consumer is not ready (i.e., not reading from producer).
            //         The value of StmData(x) is undefined in this case, so might
            //         as well substitute the same expression.
            consumer.nextData
              .subPreserveType(StmData(x)() -> producer.nextData)
              .tchk()
          }
          val newValid = {
            val cvalid =
              consumer.valid.subPreserveType(
                StmData(x)() -> producer.nextData
              )
            (cvalid && consumerCanStep).tchk()
          }
          val newAccumulators =
            producer.accumulators
              .map({ case (y, (init, next, delay)) =>
                y -> (init, Mux(producerCanStep, next, y)().tchk(), delay)
              }) ++
              consumer.accumulators
                .map({ case (y, (init, next, delay)) =>
                  val newNext = Mux(
                    consumerCanStep,
                    next.subPreserveType(StmData(x)() -> producer.nextData),
                    y
                  )().tchk()
                  y -> (init, newNext, updateDelayBy(delay, deltaDelay))
                })
          val newProducers =
            producer.producers
              .map({ case (y, (stm, ready, delay)) =>
                y -> (stm, (producerCanStep && ready).tchk(), delay)
              }) ++
              (consumer.producers - x)
                .map({ case (y, (stm, ready, delay)) =>
                  val newDelay = updateDelayBy(delay, deltaDelay)
                  y -> (stm, (consumerCanStep && ready).tchk(), newDelay)
                })

          val newAnnotations = consumer.annotations
            .flatMap({
              // Keep this match expression around as a reminder if I add more annotations
              // TODO: Combine these too?
              //       It seems like it might require some care.
              //       It probably isn't necessary anyway, since these are meant
              //       for the lowering pass.
              case NoInputsAfterLastOut | NoOutputsAfterLastIn |
                  SelfControlledOutputs =>
                None
              // Handled below
              case _: SinkAnnotation | _: NameAnnotation |
                  _: RegisterAnnotation =>
                None
            })
            .toSet[StmBuildAnnotation]
            .++(combineSinks(producer.sinkAnnotation, consumer.sinkAnnotation))
            .+(combineNames(producer.nameAnnotation, consumer.nameAnnotation))
            .++(newRegisterAnnotation)
          StmBuild(
            consumer.n,
            updateDelayBy(consumer.delay, consumerDeltaDelay),
            consumer.initData,
            newData,
            newValid,
            newAccumulators,
            newProducers
          )(annotations = newAnnotations).tchk().asInstanceOf[StmBuild]
        case Some((e, _, _)) =>
          throw new IllegalArgumentException(
            s"Expected the initial value of $x to be a StmBuild, but found $e"
          )
        case None =>
          throw new IllegalArgumentException(
            s"StmBuild does not have any producers called $x."
              + s" The stream is $consumer."
          )
      }
      assert(
        !fused.namesDefinedHere.contains(x),
        s"the stream variable ${x.name} should have been removed completely by fusion"
      )
      assert(
        fused.freeVars == consumer.freeVars,
        "fusion should not have changed the set of free variables"
      )
      assert(
        fused.typ ~= consumer.typ,
        "fusion should preserve type annotations"
      )
      assert(
        !fused.hasSyntaxSugar,
        "fusion should not introduce any syntax sugar"
      )
      fused
    }
  }

  private def combineNames(
      producerName: Option[String],
      consumerName: Option[String]
  ): NameAnnotation = {
    val p1 = producerName.getOrElse("_Unknown")
    val p2 = if (p1.contains("+")) s"($p1)" else p1
    val c1 = consumerName.getOrElse("_Unknown")
    val c2 = if (c1.contains("+")) s"($c1)" else c1
    NameAnnotation(s"$p2+$c2")
  }

  private def combineSinks(
      producerSink: Option[Expr],
      consumerSink: Option[Expr]
  ): Option[SinkAnnotation] = {
    (producerSink, consumerSink) match {
      case (Some(e1), Some(e2)) => Some(SinkAnnotation(Tuple(e1, e2)()))
      case (e1, e2) => e1.orElse(e2).flatMap(e => Some(SinkAnnotation(e)))
    }
  }

  private def combineRegisterAnnotations(
      producer: StmBuild,
      consumer: StmBuild
  ): Option[RegisterAnnotation] = {
    (producer.registerAnnotation, consumer.registerAnnotation) match {
      case (Some(p), Some(c))  => Some(RegisterAnnotation(p || c))
      case (None, Some(true))  => Some(RegisterAnnotation(true))
      case (Some(true), None)  => Some(RegisterAnnotation(true))
      case (None, None)        => None
      case (None, Some(false)) => None
      case (Some(false), None) => None
    }
  }

  def addOutputRegisters(s: StmBuild, handshake: Boolean): StmBuild = {
    if (handshake) {
      this.addOutputRegistersHandshake(s)
    } else {
      this.addOutputRegistersNoHandshake(s)
    }
  }

  private def addOutputRegistersHandshake(s: StmBuild): StmBuild = {
    val data = Param("data")(s.nextData.typ)
    val valid = Param("valid")(TyBool)
    // TODO: use StmExtendBy to fix this? Maybe the added resource usage would defeat the purpose of fusion
    // Adding these output registers leads to a problem at the last time step:
    // we're reading one more element from the input streams than we used to.
    // (We're also updating the other accumulators one time more than we used
    // to, which might cause the evaluator to complain about issues like
    // overflow, although maybe that's more a problem in the evaluator than
    // here.)
    // To address this, we need to freeze the existing accumulators and
    // producers once we reach the last time step.
    val i = Param("i")(s.n.typ)
    val freeze = i equ s.n
    val newProducers = s.producers.map({ case (x, (stm, ready, delay)) =>
      x -> (stm, And(!freeze, ready)().tchk(), delay)
    })
    val newAccumulators = (s.accumulators ++ Map[Param, (Expr, Expr, Expr)](
      data -> (Undefined(data.typ), s.nextData, Tuple()()),
      valid -> (False, s.valid, Tuple()()),
      i -> (C(0)(i.typ), Mux(s.valid, Sum(i, C(1)(i.typ))(), i)(), Tuple()())
    )).map({ case (x, (init, next, delay)) =>
      x -> (init, Mux(freeze, x, next)().tchk(), delay)
    })
    StmBuild(
      s.n,
      Tuple()(),
      Undefined(data.typ),
      data,
      valid,
      newAccumulators,
      newProducers
    )(annotations = s.annotations).tchk().asInstanceOf[StmBuild]
  }

  private def addOutputRegistersNoHandshake(s: StmBuild): StmBuild = {
    assert(s.registerAnnotation.contains(true))
    val data = Param("data")(s.nextData.typ)
    val newAccumulator = (s.initData, s.nextData, Tuple()())
    val newAnnotations = s.annotations.map({
      case RegisterAnnotation(true) => RegisterAnnotation(false)
      case a                        => a
    })
    StmBuild(
      s.n,
      s.delay,
      Undefined(Missing), // no longer used
      data,
      s.valid,
      s.accumulators + (data -> newAccumulator),
      s.producers
    )(annotations = newAnnotations).tchk().asInstanceOf[StmBuild]
  }
}
