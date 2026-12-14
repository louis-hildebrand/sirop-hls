package mhir.gen
package vhdl
package test

import mhir.gen.{
  DesignCompileFailed,
  SimulationFailed,
  SimulationTimeout,
  TestPassed,
  TestResult,
  TestbenchCompileFailed,
  UnknownFailure
}
import os.Path

import scala.io.Source
import scala.sys.process._

/** Provides methods for testing a VHDL project.
  */
object VhdlTestRunner {

  /** Test an existing VHDL project that has both a design and a testbench.
    *
    * @param dir
    *   the path to the VHDL project.
    * @return
    *   the test result.
    */
  def testExistingProject(
      dir: Path,
      options: VhdlGeneratorOptions = VhdlGeneratorOptions(),
      timeLimit: String = ""
  ): TestResult = {
    val shellScriptPath = copyTestScripts(dir, options)
    val cmd = s"$shellScriptPath $dir"
    val cmdWithTimeout =
      if (timeLimit.isBlank) cmd else s"$cmd --time-limit=$timeLimit"
    val result = cmdWithTimeout.!
    result match {
      case 0  => TestPassed
      case 4  => DesignCompileFailed
      case 5  => TestbenchCompileFailed
      case 6  => SimulationTimeout
      case 7  => SimulationFailed
      case 8  => NoTests
      case 9  => MissingVsim
      case 10 => MissingVcom
      case _  => UnknownFailure
    }
  }

  /** Copy the scripts for running VHDL simulation over to the given directory.
    *
    * @param dir
    *   the VHDL project directory.
    * @return
    *   the path to the Bash script (inside [[dir]]).
    */
  def copyTestScripts(
      dir: Path,
      options: VhdlGeneratorOptions,
      compileIpBlocks: Boolean = false
  ): Path = {
    val scriptsDir = dir / "scripts"
    os.makeDir.all(scriptsDir)
    val testShPath = scriptsDir / "test_vhdl.sh"
    os.write.over(
      testShPath,
      Source
        .fromResource("mhir/gen/vhdl/test_vhdl.sh")
        .mkString
        .replace("%{LIBRARY}%", options.library),
      perms = "rwxrwxr-x"
    )
    if (compileIpBlocks) {
      os.write.over(
        scriptsDir / "compile_ip_blocks.sh",
        Source.fromResource("mhir/gen/vhdl/compile_ip_blocks.sh").mkString,
        perms = "rwxrwxr-x"
      )
    }
    os.write.over(
      dir / "Makefile",
      Source.fromResource("mhir/gen/vhdl/Makefile").mkString
    )
    testShPath
  }
}
