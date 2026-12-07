package mhir.gen
package vhdl
package test

import mhir.debug.indent
import mhir.ir._
import os.Path

/** A sequence of outputs that a VHDL design under test is expected to produce.
  */
sealed trait TestOutput {

  /** The type of the elements within the output stream.
    */
  def elemTyp: Type

  /** The length of this stream.
    */
  def len: Int

  def vhdlDeclarations(testIndex: Int): String = {
    this.vhdlTypeDeclarations(testIndex) + "\n" +
      this.vhdlFunctionDeclarations(testIndex) + "\n" +
      this.vhdlSignalDeclarations(testIndex)
  }

  private def vhdlTypeDeclarations(testIndex: Int): String = {
    val elemTypVhdl = VhdlType(this.elemTyp).toStdLogicVec.vhdlName
    s"""type test_${testIndex}_expected_t is array (0 to ${this.len - 1}) of $elemTypVhdl;
       |
       |type test_${testIndex}_ignore_t is array (0 to ${this.len - 1}) of $elemTypVhdl;
       |""".stripMargin
  }

  protected def vhdlFunctionDeclarations(testIndex: Int): String

  private def vhdlSignalDeclarations(testIndex: Int): String = {
    s"""signal test_${testIndex}_expected : test_${testIndex}_expected_t := initialize_test_${testIndex}_expected;
       |
       |signal test_${testIndex}_ignore : test_${testIndex}_ignore_t := initialize_test_${testIndex}_ignore;
       |""".stripMargin
  }

  def vhdlStatements(testIndex: Int): String = {
    val outElemTypVhdl = VhdlType(this.elemTyp).toStdLogicVec.vhdlName
    s"""proc_out_check_$testIndex: process
       |    variable masked_actual     : $outElemTypVhdl;
       |    variable masked_expected   : $outElemTypVhdl;
       |    variable num_valid_outputs : natural range 0 to ${this.len} := 0;
       |begin
       |    ready <= 'Z';
       |    while num_valid_outputs < ${this.len} loop
       |        ready <= '1';
       |        wait until rising_edge(clk) and test_${testIndex}_started;
       |        wait for CLK_CYCLE / 4;
       |        next when valid /= '1'; -- Wait for valid output
       |        masked_actual   := data and not test_${testIndex}_ignore(num_valid_outputs);
       |        masked_expected := test_${testIndex}_expected(num_valid_outputs) and not test_${testIndex}_ignore(num_valid_outputs);
       |        assert(masked_actual = masked_expected)
       |            report "Wrong data (test $testIndex, t = " & integer'image(t) & "):" &
       |                   " expected " & to_hex_string(masked_expected) & ", actual " & to_hex_string(masked_actual) & "."
       |            severity ERROR;
       |        num_valid_outputs := num_valid_outputs + 1;
       |    end loop;
       |    ready <= 'Z';
       |    test_${testIndex}_done <= true;
       |    report "LATENCY: " & integer'image(t) & " cycles" severity NOTE;
       |    wait;
       |end process proc_out_check_$testIndex;
       |""".stripMargin
  }
}

/** A sequence of expected outputs to hard-code into the testbench source code.
  */
case class DirectTestOutput(
    data: Seq[Expr],
    ignore: Seq[Expr],
    elemTyp: Type,
    len: Int
) extends TestOutput {

  require(this.data.length == this.len)
  require(this.ignore.length == this.len)

  def elements: Iterator[(Expr, Expr)] = {
    this.data.zip(this.ignore).iterator
  }

  override protected def vhdlFunctionDeclarations(testIndex: Int): String = {
    {
      val statements = this.data.zipWithIndex
        .map({ case (x, i) =>
          val xVhdl = VhdlGenerator.valueToStdLogicVector(x)
          s"result($i) := $xVhdl;"
        })
        .mkString("\n")
      s"""function initialize_test_${testIndex}_expected return test_${testIndex}_expected_t is
         |    variable result : test_${testIndex}_expected_t;
         |begin
         |${indent(statements)}
         |    return result;
         |end function initialize_test_${testIndex}_expected;
         |""".stripMargin
    } + "\n" + {
      // TODO: Add a special case for when we're never ignoring anything?
      val statements = this.ignore.zipWithIndex
        .map({ case (x, i) =>
          val xVhdl = VhdlGenerator.valueToStdLogicVector(x)
          s"result($i) := $xVhdl;"
        })
        .mkString("\n")
      s"""function initialize_test_${testIndex}_ignore return test_${testIndex}_ignore_t is
         |    variable result : test_${testIndex}_ignore_t;
         |begin
         |${indent(statements)}
         |    return result;
         |end function initialize_test_${testIndex}_ignore;
         |""".stripMargin
    }
  }
}

object DirectTestOutput {

  def apply(data: Seq[Expr], ignore: Seq[Expr]): DirectTestOutput = {
    new DirectTestOutput(
      data,
      ignore,
      elemTyp = data.head.typ,
      len = data.length
    )
  }
}

/** A sequence of expected outputs to read from files.
  *
  * @param data
  *   the full path of the file containing the expected data.
  * @param mask
  *   the full path of the file containing output masks. This makes it possible
  *   to ignore certain parts of the output (e.g., because they are undefined).
  *   Note that invalid elements (i.e., ones where there is <i>no</i> output
  *   because the `valid` signal is lowered) are always ignored.
  * @param dir
  *   the path of the VHDL project directory.
  * @param elemTyp
  *   the type of the elements within the stream.
  * @param len
  *   the length of the stream.
  */
case class TestOutputFromFile(
    data: Path,
    mask: Path,
    dir: Path,
    elemTyp: Type,
    len: Int
) extends TestOutput {

  override protected def vhdlFunctionDeclarations(testIndex: Int): String = {
    val elemBitWidth = VhdlType(this.elemTyp).bitWidth
    val bytesPerRow = Binary.paddedBitWidth(this.elemTyp) / 8
    val initialMsb = elemBitWidth - 1
    val initialLsb = 8 * bytesPerRow - 8
    s"""impure function initialize_test_${testIndex}_expected return test_${testIndex}_expected_t is
       |    file     f      : binary_file;
       |    variable c      : character;
       |    variable row    : std_logic_vector(${elemBitWidth - 1} downto 0);
       |    variable msb    : integer range -1 to $initialMsb;
       |    variable lsb    : integer range -9 to $initialLsb;
       |    variable result : test_${testIndex}_expected_t;
       |begin
       |    file_open(f, "${this.data.relativeTo(this.dir)}");
       |    for i in 0 to ${this.len - 1} loop
       |        msb := $initialMsb;
       |        lsb := $initialLsb;
       |        while msb >= 7 loop
       |            read(f, c);
       |            row(msb downto lsb) := std_logic_vector(to_unsigned(character'pos(c), msb - lsb + 1));
       |            msb := lsb - 1;
       |            lsb := msb - 7;
       |        end loop;
       |        result(i) := row;
       |    end loop;
       |    file_close(f);
       |    return result;
       |end function initialize_test_${testIndex}_expected;
       |
       |impure function initialize_test_${testIndex}_ignore return test_${testIndex}_ignore_t is
       |    file     f      : binary_file;
       |    variable c      : character;
       |    variable row    : std_logic_vector(${elemBitWidth - 1} downto 0);
       |    variable msb    : integer range -1 to $initialMsb;
       |    variable lsb    : integer range -9 to $initialLsb;
       |    variable result : test_${testIndex}_ignore_t;
       |begin
       |    file_open(f, "${this.mask.relativeTo(this.dir)}");
       |    for i in 0 to ${this.len - 1} loop
       |        msb := $initialMsb;
       |        lsb := $initialLsb;
       |        while msb >= 7 loop
       |            read(f, c);
       |            row(msb downto lsb) := std_logic_vector(to_unsigned(character'pos(c), msb - lsb + 1));
       |            msb := lsb - 1;
       |            lsb := msb - 7;
       |        end loop;
       |        result(i) := row;
       |    end loop;
       |    file_close(f);
       |    return result;
       |end function initialize_test_${testIndex}_ignore;
       |""".stripMargin
  }
}
