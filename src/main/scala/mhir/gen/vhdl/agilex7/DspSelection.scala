package mhir.gen.vhdl
package agilex7

import com.typesafe.scalalogging.Logger
import mhir.canonicalize._
import mhir.gen.vhdl.ir._
import mhir.ir._
import mhir.logging.time
import mhir.matchers.{TyVecs, VecAccesses, VecBuilds}
import mhir.optimize.{StmOutputScheduler, PartialEvalPass => PE}
import mhir.typecheck.TypeCheck
import org.slf4j.event.Level

/** Maps multiplications to native Agilex 7 DSP blocks, where possible.
  *
  * @note
  *   intermediate insertion should be run (or re-run) <i>after</i> this pass,
  *   since this pass does not guarantee that all inputs of the DSP blocks are
  *   names, as required in VHDL.
  */
case class DspSelection(scheduler: StmOutputScheduler) {

  private implicit val logger: Logger = Logger(getClass.getName)

  def apply(s: GenStmBuild): GenStmBuild = {
    time("DSP selection", Level.DEBUG) {
      val s1 = this.recognizeDspBlocks(s)
      // TODO: Remove unnecessary chainout ports? Maybe it doesn't matter
      val s2 = DspRegisterPacking.apply(s1)
      s2
    }
  }

  private def recognizeDspBlocks(s: GenStmBuild): GenStmBuild = {
    val dependencyGraph = {
      val nodes = s.intermediates.keySet
      val edges = nodes.flatMap(x =>
        s.intermediates(x).freeVars.intersect(nodes).map(y => x -> y)
      )
      DiGraph(nodes, edges)
    }
    val intermediatesInOrder = dependencyGraph.topologicalIshOrder()
    intermediatesInOrder.foldLeft(s)({ case (s, x) =>
      recognizeSumOf2Dsp(s, x)
        .orElse(recognizeSystolicDsp(s, x))
        .getOrElse(s)
    })
  }

  private def recognizeSumOf2Dsp(
      s: GenStmBuild,
      outVar: Param
  ): Option[GenStmBuild] = {
    val (lengths, loopVars, ax, ay, bx, by, cin) =
      s.intermediates(outVar) match {
        case ExprAccumulator(
              None,
              ExprIntermediate(
                VSumOf2Products(lengths, loopVars, ax, ay, bx, by, cin)
              )
            ) =>
          (lengths, loopVars, ax, ay, bx, by, cin)
        case ForGenerateIntermediate(
              loopVars,
              lengths,
              // TODO: This is pretty annoying. Can I get the ClassifyVecAccumulators pass to not do this?
              VecShiftLeftAccumulator(
                1,
                None,
                SumOf2Products(ax, ay, bx, by, cin)
              )
            ) =>
          (lengths :+ 1, loopVars :+ Param("tmp")(U32), ax, ay, bx, by, cin)
        case _ =>
          return None
      }
    // Need to ensure the following conditions are met:
    //    (C1) The chainin port of an agilex_mac2 must be either
    //          (a) open (i.e., 0), or
    //          (b) connected to the chainout port of another DSP.
    //    (C2) The width of the chainin/chainout ports cannot exceed 44 bits.
    // ---------------------------------------------------------------------
    // (C2) Check bitwidths
    val resultTyp = loopVars.foldLeft(outVar.typ)({ case (typ, _) =>
      val TyVec(elemTyp, _) = typ
      elemTyp
    })
    val (typesOk, enableChainOut) =
      typesOkForSumof2Dsp(cin.typ, ax.typ, ay.typ, bx.typ, by.typ, resultTyp)
    if (!typesOk) {
      return None
    }
    // (C1) The chainin port must be connected to another DSP, or else to zero
    getCombinedChainin(s, cin, loopVars, lengths, 64) match {
      case Some(chainin) =>
        val madd = AgilexMadd(ax, ay, bx, by, chainin, pipeline = 0)
        val loopBounds = {
          // e.g., if the vector length is 4 then the loop goes from 0 to 3
          lengths.map(_ - 1)
        }
        val newForGen =
          ForGenerateIntermediate(loopVars, loopBounds, madd)
        val result = if (enableChainOut) {
          addDspWithChainout(s, None, outVar, newForGen, 64)
        } else {
          GenStmBuild(
            data = s.data,
            valid = s.valid,
            producers = s.producers,
            intermediates = s.intermediates.-(outVar).+(outVar -> newForGen)
          )
        }
        assert(
          result.freeVars == s.freeVars,
          s"free variables changed: ${s.freeVars} to ${result.freeVars}"
        )
        Some(result)
      case None => None
    }
  }

  private def recognizeSystolicDsp(
      s: GenStmBuild,
      x: Param
  ): Option[GenStmBuild] = {
    (s, x, s.intermediates(x)) match {
      case (
            s,
            macB,
            ExprAccumulator(
              None,
              ExprIntermediate(
                VBasicMac(
                  lengthsB,
                  loopVarsB,
                  bx,
                  by,
                  chaininB @ VecAccesses(macA: Param, indicesB)
                )
              )
            )
          )
          if indicesB == loopVarsB
            && !bx.freeVars.contains(macA)
            && !by.freeVars.contains(macB) =>
        // Need to ensure the following conditions are met:
        //    (C1) Suppose macB looks like bx*by + macA and macA looks like
        //         ax*ay + c.
        //         Don't merge these into an agilex_mac2 instance if macA is
        //         used elsewhere.
        //         In other words, I want to be able to delete macA immediately
        //         to be sure I don't accidentally increase the number of
        //         multiplications.
        //    (C2) The chainin port of an agilex_mac2 must be either
        //          (a) open (i.e., 0), or
        //          (b) connected to the chainout port of another DSP.
        //    (C3) The width of the result cannot exceed 44 bits.
        //    (C4) The loop bounds must be the same for macA and macB.
        // ---------------------------------------------------------------------
        // (C1) Check if macA is used elsewhere
        // TODO: Create a dependency graph beforehand to avoid this O(n^2) behaviour?
        //       DSP selection doesn't seem to be particularly slow at the
        //       moment, so maybe it's not such a big deal.
        //       The current dependency graph is not quite good enough because
        //       it only includes intermediates---not producers, data, or valid.
        val macAUsedElsewhere = (
          s.data.freeVars.contains(macA) ||
            s.valid.freeVars.contains(macA) ||
            s.producers.exists({ case (_, (_, ready)) =>
              ready.freeVars.contains(macA)
            }) ||
            s.intermediates.exists({ case (y, i) =>
              y != macB && i.freeVars.contains(macA)
            })
        )
        if (macAUsedElsewhere) {
          return None
        }
        s.intermediates.get(macA) match {
          case Some(
                ExprAccumulator(
                  None,
                  ExprIntermediate(
                    VBasicMac(lengthsA, loopVarsA, ax, ay, chaininA)
                  )
                )
              ) =>
            // (C4) Check loop bounds
            if (lengthsA != lengthsB) {
              return None
            }
            // (C3) Check bitwidths
            val resultTyp = loopVarsA.foldLeft(x.typ)({ case (typ, _) =>
              val TyVec(elemTyp, _) = typ
              elemTyp
            })
            val typesOk = areTypesOkForSystolicDsp(
              chaininA.typ,
              ax.typ,
              ay.typ,
              chaininB.typ,
              bx.typ,
              by.typ,
              resultTyp
            )
            if (!typesOk) {
              return None
            }
            // (C2) The chainin port must be connected to another DSP, or else to zero
            val chainin =
              getCombinedChainin(s, chaininA, loopVarsA, lengthsA, 44) match {
                case Some(x) => x
                case None    => return None
              }
            val varsAB = loopVarsA.map(_.freshCopy)
            val newForGen = {
              val subsA = loopVarsA.zip(varsAB).toMap[Expr, Expr]
              val subsB = loopVarsB.zip(varsAB).toMap[Expr, Expr]
              val newDsp = AgilexMac2(
                ax.subPreserveType(subsA),
                ay.subPreserveType(subsA),
                bx.subPreserveType(subsB),
                by.subPreserveType(subsB),
                chainin.subPreserveType(subsA),
                pipeline = 0
              )
              val loopBounds = {
                // e.g., if the vector length is 4 then the loop goes from 0 to 3
                lengthsA.map(_ - 1)
              }
              ForGenerateIntermediate(varsAB, loopBounds, newDsp)
            }
            val result = addDspWithChainout(s, Some(macA), macB, newForGen, 44)
            assert(
              result.freeVars == s.freeVars,
              s"free variables changed: ${s.freeVars} to ${result.freeVars}"
            )
            Some(result)
          case _ => None
        }
      case _ => None
    }
  }

  private def typesOkForSumof2Dsp(
      chainin: Type,
      ax: Type,
      ay: Type,
      bx: Type,
      by: Type,
      result: Type
  ): (Boolean, Boolean) = {
    val signed = chainin match {
      case t: TyAnyInt => t.signed
      case _           => return (false, false)
    }
    val ok = bitwidthOk(chainin, 64, 64, signed) &&
      bitwidthOk(ax, 18, 18, signed) &&
      bitwidthOk(ay, 19, 18, signed) &&
      bitwidthOk(bx, 18, 18, signed) &&
      bitwidthOk(by, 19, 18, signed) &&
      bitwidthOk(result, Int.MaxValue, Int.MaxValue, signed)
    val chainout = ok && bitwidthOk(result, 64, 64, signed)
    (ok, chainout)
  }

  private def areTypesOkForSystolicDsp(
      chaininA: Type,
      ax: Type,
      ay: Type,
      chaininB: Type,
      bx: Type,
      by: Type,
      result: Type
  ): Boolean = {
    val signed = chaininA match {
      case t: TyAnyInt => t.signed
      case _           => return false
    }
    bitwidthOk(chaininA, 44, 44, signed) &&
    bitwidthOk(ax, 18, 18, signed) &&
    bitwidthOk(ay, 19, 18, signed) &&
    bitwidthOk(chaininB, 44, 44, signed) &&
    bitwidthOk(bx, 18, 18, signed) &&
    bitwidthOk(by, 19, 18, signed) &&
    bitwidthOk(result, 44, 44, signed)
  }

  private def bitwidthOk(
      typ: Type,
      maxIfSigned: Int,
      maxIfUnsigned: Int,
      expectSigned: Boolean
  ): Boolean = {
    typ match {
      case TySInt(w) if expectSigned  => w <= maxIfSigned
      case TyUInt(w) if !expectSigned => w <= maxIfUnsigned
      case _                          => false
    }
  }

  private def getCombinedChainin(
      s: GenStmBuild,
      chainin: Expr,
      loopVars: Seq[Param],
      loopLengths: Seq[Int],
      desiredWidth: Int
  ): Option[Expr] = {
    chainin match {
      case z @ IntCst(0) =>
        val typ = z.typ.asInstanceOf[TyAnyInt]
        Some(C(0)(typ.withWidth(desiredWidth)))
      case TupleAccess(va @ VecAccesses(x: Param, indices), IntCst(0)) =>
        val indicesMatchLoopVars = indices
          .zip(loopVars)
          .zip(loopLengths)
          .forall({
            // If the index is 0 and the loopVar goes from 0 to 0, that's fine too
            case ((IntCst(0), _), 1) => true
            case ((i1, i2), _)       => i1 == i2
          })
        if (!indicesMatchLoopVars) {
          return None
        }
        s.intermediates.get(x) match {
          case Some(
                // TODO: Can you really have a dsp_sumof2 reading from a dsp_systolic, for example?
                ForGenerateIntermediate(loopVars, _, _: AgilexDsp)
              ) if loopVars.length == indices.length =>
            va.typ match {
              case TyTuple(TyAnyInt(w), TyAnyInt(w2))
                  if w <= desiredWidth && w2 == desiredWidth =>
                Some(VecAccesses(x, indices).__1.tchk())
              case _ =>
                throw new AssertionError(
                  s"output from $x has type ${x.typ}; expected a 2-tuple (i{w}, i$desiredWidth) with w <= $desiredWidth"
                )
            }
          case _ => None
        }
      case _ => None
    }
  }

  private def addDspWithChainout(
      s: GenStmBuild,
      macA: Option[Param],
      macB: Param,
      newForGen: ForGenerateIntermediate,
      chainoutWidth: Int
  ): GenStmBuild = {
    val TyVecs(bElemTyp: TyAnyInt, bLengths) = macB.typ
    val newTyp = TyVecs(
      // (result, chainout)
      TyTuple(bElemTyp, bElemTyp.withWidth(chainoutWidth)),
      bLengths
    )
    val newParam = Param(macB.prefix)(newTyp)
    val macBReplacement = VecBuilds(
      bLengths.reverse,
      newForGen.loopVars,
      VecAccesses(newParam, newForGen.loopVars).__0
    ).tchk()
    val subs = Map[Expr, Expr](macB -> macBReplacement)
    GenStmBuild(
      // TODO: Won't partial evaluation slow things down too much?
      data = PE.partialEval(s.data.subPreserveType(subs)),
      valid = PE.partialEval(
        s.valid.subPreserveType(subs)
      ),
      producers = s.producers.map({ case (x, (p, ready)) =>
        val newReady = PE.partialEval(ready.subPreserveType(subs))
        x -> (p, newReady)
      }),
      intermediates = s.intermediates
        .--(macA.toSeq)
        .-(macB)
        .map({ case (x, i) =>
          x -> i.substitute(subs).map(PE.partialEval(_))
        })
        .+(newParam -> newForGen)
    )
  }
}

private object VSumOf2Products {
  def unapply(
      e: Expr
  ): Option[(Seq[Int], Seq[Param], Expr, Expr, Expr, Expr, Expr)] = {
    e match {
      case VecBuilds(lengths, variables, SumOf2Products(ax, ay, bx, by, c)) =>
        Some((lengths, variables, ax, ay, bx, by, c))
      case _ => None
    }
  }
}

private object SumOf2Products {
  def unapply(
      e: Expr
  ): Option[(Expr, Expr, Expr, Expr, Expr)] = {
    e match {
      // TODO: Check similar cases where the terms are in a different order?
      case Sum(
            chainin,
            Prod(PadOrIntCst(ax), PadTo(ay, _)),
            Prod(PadOrIntCst(bx), PadTo(by, _))
          ) =>
        Some((ax, ay, bx, by, chainin))
      case sum @ Sum(
            Prod(PadOrIntCst(ax), PadTo(ay, _)),
            Prod(PadOrIntCst(bx), PadTo(by, _))
          ) =>
        // Use width 1 because i0 is not a valid type
        val zTyp = sum.typ.asInstanceOf[TyAnyInt].withWidth(1)
        Some((ax, ay, bx, by, C(0)(zTyp)))
      case _ =>
        None
    }
  }
}

private object VBasicMac {
  def unapply(e: Expr): Option[(Seq[Int], Seq[Param], Expr, Expr, Expr)] = {
    e match {
      case VecBuilds(lengths, variables, BasicMac(x, y, chainin)) =>
        Some((lengths, variables, x, y, chainin))
      case _ => None
    }
  }
}

private object BasicMac {
  def unapply(e: Expr): Option[(Expr, Expr, Expr)] = {
    e match {
      case Sum(chainin, Prod(PadOrIntCst(x), PadTo(y, _))) =>
        Some((x, y, chainin))
      case Sum(Prod(PadOrIntCst(x), PadTo(y, _)), chainin) =>
        Some((x, y, chainin))
      case prod @ Prod(PadOrIntCst(x), PadTo(y, _)) =>
        // Use width 1 because i0 is not a valid type
        val zTyp = prod.typ.asInstanceOf[TyAnyInt].withWidth(1)
        Some((x, y, C(0)(zTyp)))
      case _ =>
        None
    }
  }
}

// TODO: Deduplicate this code
private object PadOrIntCst {
  def unapply(e: Expr): Option[Expr] = {
    e match {
      case PadTo(x, _) => Some(x)
      case IntCst(k) =>
        val originalTyp = e.typ.asInstanceOf[TyAnyInt]
        val typ = originalTyp.shrinkToFit(k)
        if (typ.w < originalTyp.w) {
          Some(IntCst(k)(typ))
        } else {
          None
        }
      case _ => None
    }
  }
}
