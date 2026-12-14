package mhir.gen
package vhdl

import com.typesafe.scalalogging.Logger
import mhir.delay.{
  DiscardAccumulatorDelays,
  RegisterAnnotationInserter,
  RegisterAnnotationInsertionStrategy
}
import mhir.gen.vhdl.test.{
  DirectTestInput,
  TestSuiteIO,
  VhdlTestRunner,
  VhdlTestbenchGenerator
}
import mhir.ir._
import org.slf4j.event.Level
import mhir.logging.time

object VhdlUnitTestRunner {

  private val VHDL_DIR = os.pwd / "src" / "test" / "vhdl"
  private[vhdl] val VHDL_TEST_DIR = VHDL_DIR / "auto_tests"

  private implicit val logger: Logger = Logger(getClass.getName)

  def testExpr(
      e0: Expr,
      inputs: Seq[Seq[DirectTestInput]] = Seq(Seq()),
      options: VhdlGeneratorOptions = VhdlGeneratorOptions(),
      timeLimit: String = "5m"
  ): TestResult = {
    require(inputs.nonEmpty)
    val e = {
      val e1 = DiscardAccumulatorDelays.apply(e0)
      val e2 = RegisterAnnotationInserter(
        handshake = options.handshake,
        strategy = RegisterAnnotationInsertionStrategy.Always
      ).apply(e1)
      e2
    }
    os.remove.all(VHDL_TEST_DIR)
    os.makeDir.all(VHDL_TEST_DIR)
    time("generating VHDL design", Level.DEBUG) {
      VhdlGenerator.emitVhdl(e, VHDL_TEST_DIR, options)
    }
    time("generating VHDL testbench", Level.DEBUG) {
      VhdlTestbenchGenerator.makeTestbench(
        inputs,
        e,
        VHDL_TEST_DIR,
        options = options
      )
    }
    time("running simulation", Level.DEBUG) {
      VhdlTestRunner.testExistingProject(
        VHDL_TEST_DIR,
        options,
        timeLimit = timeLimit
      )
    }
  }

  def testWithoutHandshake(
      e0: Expr,
      io: TestSuiteIO,
      options: VhdlGeneratorOptions = VhdlGeneratorOptions(),
      timeLimit: String = "5m"
  ): TestResult = {
    val updatedOptions = options.copy(handshake = false)
    val e = RegisterAnnotationInserter(
      handshake = false,
      strategy = RegisterAnnotationInsertionStrategy.Always
    ).apply(e0)
    os.remove.all(VHDL_TEST_DIR)
    os.makeDir.all(VHDL_TEST_DIR)
    time("generating VHDL design", Level.DEBUG) {
      VhdlGenerator.emitVhdl(e, VHDL_TEST_DIR, options = updatedOptions)
    }
    time("generating VHDL testbench", Level.DEBUG) {
      VhdlTestbenchGenerator.makeDirectTestbench(
        io,
        VHDL_TEST_DIR,
        testNotReady = false,
        options = updatedOptions
      )
    }
    time("running simulation", Level.DEBUG) {
      VhdlTestRunner.testExistingProject(
        VHDL_TEST_DIR,
        options,
        timeLimit = timeLimit
      )
    }
  }
}
