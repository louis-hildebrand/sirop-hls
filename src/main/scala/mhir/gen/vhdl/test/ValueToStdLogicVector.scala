package mhir.gen.vhdl.test

import mhir.canonicalize._
import mhir.ir._
import mhir.typecheck._

object ValueToStdLogicVector {

  def apply(v: Expr): String = {
    mhir.eval.eval(v).tchk() match {
      case Undefined(typ) =>
        val IntCst(w) = typ.bitwidth
        (0 until w.toInt).map(_ => "X").mkString("\"", "", "\"")
      case False => "\"0\""
      case True  => "\"1\""
      case c: IntCst =>
        c.typ.asInstanceOf[TyAnyInt] match {
          case TyAnyInt(w) if w > 31 => "\"" + Binary.int2bin(c) + "\""
          case TyUInt(w) => s"std_logic_vector(to_unsigned(${c.i}, $w))"
          case TySInt(w) => s"std_logic_vector(to_signed(${c.i}, $w))"
        }
      case c: FixCst =>
        ValueToStdLogicVector(C(c.numer)(c.typ.t))
      case Tuple(elems @ _*) =>
        if (elems.isEmpty) {
          "\"\""
        } else {
          elems
            .map(ValueToStdLogicVector.apply)
            .map(x => s"($x)")
            .mkString(" & ")
        }
      case vec: VecLiteral =>
        ValueToStdLogicVector(Tuple(vec.elems: _*)())
      case _ =>
        throw new IllegalArgumentException(
          s"Cannot convert value $v to a std_logic_vector. Is it really a value?"
        )
    }
  }
}
