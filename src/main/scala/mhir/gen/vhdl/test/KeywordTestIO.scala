package mhir.gen.vhdl
package test

import mhir.ir.Param

/** Inputs and expected outputs for testing a VHDL design, where the inputs are
  * associated with parameters (rather than passed by position).
  *
  * @param inputs
  *   the inputs to provide to the design.
  * @param expectedOutput
  *   the expected output.
  */
case class KeywordTestIO(
    inputs: Map[Param, TestInput],
    expectedOutput: TestOutput
) {

  def vhdlDeclarations(testIndex: Int): String = {
    s"""-- TEST $testIndex DECLARATIONS ---------------------------------------------------------
       |signal test_${testIndex}_started : boolean := false;
       |signal test_${testIndex}_done    : boolean := false;
       |""".stripMargin +
      this.inputs.toSeq
        .sortBy({ case (x, _) => x.name })
        .map({ case (x, t) => t.vhdlDeclarations(testIndex, x) })
        .mkString("", "\n", "\n") +
      this.expectedOutput.vhdlDeclarations(testIndex)
  }

  def vhdlProcedureDeclaration(testIndex: Int): String = {
    s"""procedure run_test_$testIndex is
       |begin
       |    wait until rising_edge(clk);
       |    reset <= '1';
       |    test_${testIndex}_started <= true;
       |    wait until rising_edge(clk);
       |    reset <= '0';
       |    wait until test_${testIndex}_done;
       |    report "Test $testIndex done." severity NOTE;
       |end procedure run_test_$testIndex;
       |""".stripMargin
  }

  def vhdlStatements(testIndex: Int): String = {
    this.inputs.toSeq
      .sortBy({ case (x, _) => x.name })
      .map({ case (x, t) => t.vhdlStatements(testIndex, x) })
      .mkString("", "\n", "\n") +
      this.expectedOutput.vhdlStatements(testIndex)
  }
}
