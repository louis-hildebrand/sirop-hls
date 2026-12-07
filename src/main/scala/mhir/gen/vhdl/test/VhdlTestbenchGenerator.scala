package mhir.gen
package vhdl
package test

import com.typesafe.scalalogging.Logger
import mhir.canonicalize._
import mhir.debug.indent
import mhir.gen.vhdl.ir.FlatPipeline
import mhir.ir._
import mhir.logging.time
import mhir.sugar._
import mhir.typecheck.{TypeCheck, TypeChecker}
import org.slf4j.event.Level
import os.Path

object VhdlTestbenchGenerator {

  private implicit val logger: Logger = Logger(getClass.getName)

  /** Create a testbench for a VHDL design.
    *
    * @param inputs
    *   the inputs to provide to the design.
    * @param e
    *   the expression from which VHDL was generated. This will be used to
    *   determine the expected output.
    * @param dir
    *   the directory of the VHDL project (the whole directory containing the
    *   design, not the `test` subdirectory).
    */
  def makeTestbench(
      inputs: Seq[Seq[DirectTestInput]],
      e: Expr,
      dir: Path,
      testNotReady: Boolean = true,
      options: VhdlGeneratorOptions = VhdlGeneratorOptions()
  ): Unit = {
    require(inputs.nonEmpty)
    val io = TestSuiteIO(inputs.map({ in =>
      val (out, inputsByVar) = getExpectedOutput(e, in)
      KeywordTestIO(inputsByVar, out)
    }))
    makeTestbench(io, dir, testNotReady = testNotReady, options = options)
  }

  /** Make a testbench where all inputs and expected outputs are stored in
    * files.
    *
    * @param io
    *   the expected inputs and outputs. These may or may not already be stored
    *   in files.
    * @param dir
    *   the directory of the VHDL project (the whole directory containing the
    *   design, not the test subdirectory).
    * @param testNotReady
    *   whether to test that the design behaves correctly when the consumer is
    *   not ready. If `false`, the testbench will immediately raise the `ready`
    *   signal and keep it raised the whole time.
    */
  def makeFileBasedTestbench(
      io: PositionalTestIO,
      dir: Path,
      testNotReady: Boolean = false,
      options: VhdlGeneratorOptions = VhdlGeneratorOptions()
  ): Unit = {
    val testDir = dir / "test"
    os.makeDir.all(testDir)

    val inputsByVar = toNamedArgs(io.inputs)
    val fileInputsByVar = inputsByVar.map({
      case (x, in: DirectTestInput) =>
        val dataFile = testDir / s"${x.name}_data.bin"
        val validFile = testDir / s"${x.name}_valid.bin"
        val fileInput = TestInputFromFiles(
          data = dataFile,
          valid = validFile,
          dir = dir,
          elemTyp = in.elemTyp,
          len = in.len
        )
        time("writing input files", Level.DEBUG) {
          emitTestInputFiles(data = fileInput.data, valid = fileInput.valid, in)
        }
        x -> fileInput
      case (x, in: TestInputFromFiles) => x -> in
    })

    val fileOutput = io.expectedOutput match {
      case out: DirectTestOutput =>
        val dataFile = testDir / "out_data.bin"
        val maskFile = testDir / "out_mask.bin"
        val fileOutput = TestOutputFromFile(
          data = dataFile,
          mask = maskFile,
          dir = dir,
          elemTyp = io.expectedOutput.elemTyp,
          len = io.expectedOutput.len
        )
        time("writing output files", Level.DEBUG) {
          emitTestOutputFiles(
            data = fileOutput.data,
            mask = fileOutput.mask,
            out
          )
        }
        fileOutput
      case out: TestOutputFromFile => out
    }

    makeTestbench(
      io = TestSuiteIO(Seq(KeywordTestIO(fileInputsByVar, fileOutput))),
      dir = dir,
      testNotReady = testNotReady,
      options = options
    )
  }

  def makeDirectTestbench(
      io: TestSuiteIO,
      dir: Path,
      testNotReady: Boolean,
      options: VhdlGeneratorOptions = VhdlGeneratorOptions()
  ): Unit = {
    require(
      options.handshake || !testNotReady,
      "cannot use testNotReady with handshake=false"
    )
    val testDir = dir / "test"
    os.makeDir.all(testDir)

    makeTestbench(io, dir = dir, testNotReady = testNotReady, options = options)
  }

  def makeDirectTestbenchFromPositionalInputs(
      inputs: Seq[DirectTestInput],
      expectedOutput: DirectTestOutput,
      dir: Path,
      testNotReady: Boolean,
      options: VhdlGeneratorOptions = VhdlGeneratorOptions()
  ): Unit = {
    require(
      options.handshake || !testNotReady,
      "cannot use testNotReady with handshake=false"
    )
    val testDir = dir / "test"
    os.makeDir.all(testDir)

    val inputsByVar = toNamedArgs(inputs)

    makeTestbench(
      io = TestSuiteIO(Seq(KeywordTestIO(inputsByVar, expectedOutput))),
      dir = dir,
      testNotReady = testNotReady,
      options = options
    )
  }

  /** Creates a testbench for a VHDL design.
    *
    * @param io
    *   the expected inputs and outputs.
    * @param dir
    *   the directory of the VHDL project (the whole directory containing the
    *   design, not the `test` subdirectory).
    */
  private def makeTestbench(
      io: TestSuiteIO,
      dir: Path,
      testNotReady: Boolean,
      options: VhdlGeneratorOptions
  ): Unit = {
    val str = Testbench(io).toVhdl(options)
    val testDir = dir / "test"
    os.makeDir.all(testDir)
    val testbenchFile = testDir / s"test_${options.topName}.vhd"
    if (os.isFile(testbenchFile)) os.remove(testbenchFile)
    os.write(testbenchFile, str)
  }

  private def toNamedArgs[T <: TestInput](inputs: Seq[T]): Map[Param, T] = {
    if (inputs.length == 1) {
      inputs
        .map({ in =>
          val x = Param(s"I", -1)(TyStm(in.elemTyp, -1))
          x -> in
        })
        .toMap
    } else {
      inputs.zipWithIndex
        .map({ case (in, i) =>
          val x = Param(s"I$i", -1)(TyStm(in.elemTyp, -1))
          x -> in
        })
        .toMap
    }
  }

  private val ChunkSize = 1000

  private def emitTestInputFiles(
      data: Path,
      valid: Path,
      in: DirectTestInput
  ): Unit = {
    os.remove(data)
    os.remove(valid)
    for (xs <- in.elements.grouped(ChunkSize)) {
      val binaryData = xs.map({
        case Some(v) => Binary(v)
        case None    => Binary(mhir.eval.eval(AllZero(in.elemTyp)))
      })
      os.write.append(data, binaryData)

      // TODO: Pack this data even further?
      val binaryValid = xs.map({
        case Some(_) => Array((0 until 8).map(_ => 1.toByte): _*)
        case None    => Array((0 until 8).map(_ => 0.toByte): _*)
      })
      os.write.append(valid, binaryValid)
    }
  }

  private def emitTestOutputFiles(
      data: Path,
      mask: Path,
      out: DirectTestOutput
  ): Unit = {
    os.remove(data)
    os.remove(mask)
    for (xs <- out.elements.grouped(ChunkSize)) {
      val binaryData = xs.map({ case (data, _) => Binary(data) })
      os.write.append(data, binaryData)

      val binaryMask = xs.map({ case (_, ignore) => Binary(ignore) })
      os.write.append(mask, binaryMask)
    }
  }

  def valueToStdLogicVector(v: Expr): String = {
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
        valueToStdLogicVector(C(c.numer)(c.typ.t))
      case Tuple(elems @ _*) =>
        if (elems.isEmpty) {
          "\"\""
        } else {
          elems.map(valueToStdLogicVector).map(x => s"($x)").mkString(" & ")
        }
      case vec: VecLiteral =>
        valueToStdLogicVector(Tuple(vec.elems: _*)())
      case _ =>
        throw new IllegalArgumentException(
          s"Cannot convert value $v to a std_logic_vector. Is it really a value?"
        )
    }
  }

  /** Find the expected output by passing all the given inputs. Also record
    * which parameter each input corresponds to.
    */
  private def getExpectedOutput(
      e: Expr,
      inputs: Seq[DirectTestInput]
  ): (DirectTestOutput, Map[Param, DirectTestInput]) = {
    val (params, _) = e match {
      case s: StmBuild => (Seq(), s)
      case let: LetStm => (Seq(), let)
      case f: Function => TypeChecker.unwrapTopLevelFunction(f)
      case e =>
        throw new IllegalArgumentException(
          s"I don't know how to find expected output for expression $e."
        )
    }
    if (inputs.length != params.length) {
      throw new IllegalArgumentException(
        s"Wrong number of arguments."
          + s" Expected ${params.length}, got ${inputs.length}."
      )
    }
    val (body, inputExprs) = inputs.foldLeft((e, Map[Param, Expr]()))({
      case ((Function(x, body), inputExprs), in) =>
        val inExpr = StmLiteral(in.elements.flatten.toSeq: _*)()
        (body, inputExprs + (x -> inExpr))
      case _ =>
        throw new IllegalArgumentException(
          "argument has no corresponding param"
        )
    })
    val inputByParam = params.zip(inputs).toMap
    val outputs = {
      val StmLiteral(physical, logical) =
        mhir.eval.eval(body, inputs = inputExprs)
      assert(
        physical.isEmpty,
        "TODO: update VhdlTestbenchGenerator.getExpectedOutput to support physical prefix"
      )
      DirectTestOutput(logical, logical.map(e => AllZero(e.typ)))
    }
    (outputs, inputByParam)
  }
}
