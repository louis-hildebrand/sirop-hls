package mhir.gen.vhdl

import mhir.canonicalize._
import mhir.delay.RegisterAnnotationInsertionStrategy.Auto
import mhir.delay.{
  RegisterAnnotationInserter,
  RegisterAnnotationInsertionStrategy
}
import mhir.gen.CodegenError
import mhir.ir._
import mhir.sugar._
import mhir.sugar.handshake.StmDrop
import mhir.typecheck._
import org.scalatest.funsuite.AnyFunSuite

/** Tests for the error messages raised by the VHDL generator.
  *
  * These are separate from [[VhdlGeneratorTests]] because those are marked with
  * [[mhir.testing.HardwareTest]], so I often skip them. The error cases do not
  * need ModelSim, so I can run them more regularly (e.g., in the pre-commit
  * hook).
  */
class VhdlGeneratorErrorTests extends AnyFunSuite {

  private def prepare(
      e: Expr,
      handshake: Boolean = true,
      strategy: RegisterAnnotationInsertionStrategy = Auto
  ): Expr = {
    RegisterAnnotationInserter(handshake = handshake, strategy = strategy)
      .apply(e.tchk().lower)
  }

  test("s => StmConcat(s, s)") {
    val n = 5
    val s = Param("s", -1)(TyStm(U8, n))
    val concat = StmConcat(s, s).tchk().lower
    val f = this.prepare(Function(s, concat)())
    val exc = intercept[IllegalArgumentException](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR)
    )
    assert(exc.getMessage.contains("Top-level parameter s is used 2 times."))
  }

  test("s => StmZip(StmTake(s, 2), StmDrop(s, n-2))") {
    val n = 5
    val s = Param("s", -1)(TyStm(U8, n))
    val zip = StmZip(StmTake(s, 2)(), StmDrop(s, n - 2)())().tchk().lower
    val f = this.prepare(Function(s, zip)())
    val exc = intercept[IllegalArgumentException](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR)
    )
    assert(exc.getMessage.contains("Top-level parameter s is used 2 times."))
  }

  test("s => let s0 = s in StmZip(s0, s)") {
    val n = 5
    val s = Param("my_input", -1)(TyStm(U8, n))
    val s0 = Param("s0")(TyStm(U8, n))
    val zip = StmZip(s0, s)().tchk().lower
    val f = this.prepare(Function(s, LetStm(1, s0, s, zip)())())
    val exc = intercept[IllegalArgumentException](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR)
    )
    assert(
      exc.getMessage.contains("Top-level parameter my_input is used 2 times.")
    )
  }

  test("LetStm:NonzeroBufferWithoutHandshaking") {
    val s = Param("s")(TyStm(U8, 10))
    val f = this.prepare(
      Function(
        s,
        LetStm(3, s, s, SimpleZip(s, SimpleMap(s, x => x + C(5)(U8))))()
      )()
    )
    val options = VhdlGeneratorOptions(handshake = false)
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "cannot generate letstm with a nonzero buffer size (3) when the handshake protocol is disabled"
      )
    )
  }

  test("ReservedWordInEntityName:Map") {
    val f =
      this.prepare(TyStm(U8, 64) ::+ (s => SimpleMap(s, x => x + C(5)(U8))))
    val options = VhdlGeneratorOptions(topName = "map")
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "cannot generate entity 'map', since its name is a reserved keyword in VHDL"
      )
    )
  }

  test("ReservedWordInEntityName:Buffer") {
    val f = this.prepare(TyStm(U8, 64) ::+ (s => SimpleNop(s)))
    val options = VhdlGeneratorOptions(topName = "buffer")
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "cannot generate entity 'buffer', since its name is a reserved keyword in VHDL"
      )
    )
  }

  test("ReservedWordInInputStreamName:Begin") {
    val x = Param("begin", -1)(TyStm(I16, 100))
    val f = this.prepare(Function(x, SimpleMap(x, x => x * C(3)(I16)))())
    val options = VhdlGeneratorOptions(handshake = false)
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "'begin' cannot be used as an input stream name, since it is a reserved keyword in VHDL"
      )
    )
  }

  test("ReservedWordInInputStreamName:Body") {
    val x = Param("body", -1)(TyStm(I16, 100))
    val f = this.prepare(Function(x, SimpleMap(x, x => x * C(3)(I16)))())
    val options = VhdlGeneratorOptions(handshake = false)
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "'body' cannot be used as an input stream name, since it is a reserved keyword in VHDL"
      )
    )
  }

  test("ReservedWordInOutputStreamName:Out") {
    val x = Param("s", -1)(TyStm(I16, 100))
    val f = this.prepare(Function(x, SimpleMap(x, x => x * C(3)(I16)))())
    val options = VhdlGeneratorOptions(handshake = false, outName = Some("out"))
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "'out' cannot be used as an output stream name, since it is a reserved keyword in VHDL"
      )
    )
  }

  test("ReservedWordInOutputStreamName:Next") {
    val x = Param("s", -1)(TyStm(I16, 100))
    val f = this.prepare(Function(x, SimpleMap(x, x => x * C(3)(I16)))())
    val options =
      VhdlGeneratorOptions(handshake = false, outName = Some("next"))
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "'next' cannot be used as an output stream name, since it is a reserved keyword in VHDL"
      )
    )
  }

  test("NameClash:InputStreamCalledData") {
    val x = Param("data", -1)(TyStm(I16, 100))
    val f = this.prepare(Function(x, SimpleMap(x, x => x * C(3)(I16)))())
    val options = VhdlGeneratorOptions(handshake = false)
    val exc = intercept[CodegenError](
      VhdlGenerator.emitVhdl(f, VhdlUnitTestRunner.VHDL_TEST_DIR, options)
    )
    assert(
      exc.getMessage.contains(
        "'data' cannot be used as an input stream name, since it is also used for the output stream"
      )
    )
  }
}
