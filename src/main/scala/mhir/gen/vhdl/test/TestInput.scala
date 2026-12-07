package mhir.gen
package vhdl
package test

import mhir.canonicalize._
import mhir.debug.indent
import mhir.ir._
import mhir.typecheck.TypeCheck
import os.Path

/** A sequence of inputs to provide to a VHDL design under test.
  */
sealed trait TestInput {

  /** The type of the elements in this input stream.
    */
  def elemTyp: Type

  /** The length of the input sequence, including invalid elements.
    */
  def len: Int

  def vhdlDeclarations(testIndex: Int, input: Param): String = {
    this.vhdlTypeDeclarations(testIndex, input) + "\n" +
      this.vhdlFunctionDeclarations(testIndex, input) + "\n" +
      this.vhdlSignalDeclarations(testIndex, input)
  }

  private def vhdlTypeDeclarations(testIndex: Int, input: Param): String = {
    val elemTypVhdl = VhdlType(this.elemTyp).toStdLogicVec.vhdlName
    // TODO: Define VHDL constant for the length instead of hard-coding it everywhere?
    //       (In case I ever want to manually tweak the testbench.)
    s"""type test_${testIndex}_${input.name}_data_t is array (0 to ${this.len - 1}) of $elemTypVhdl;
       |
       |type test_${testIndex}_${input.name}_valid_t is array (0 to ${this.len - 1}) of std_logic;
       |""".stripMargin
  }

  protected def vhdlFunctionDeclarations(testIndex: Int, input: Param): String

  private def vhdlSignalDeclarations(testIndex: Int, input: Param): String = {
    s"""signal test_${testIndex}_${input.name}_data  : test_${testIndex}_${input.name}_data_t  := initialize_test_${testIndex}_${input.name}_data;
       |
       |signal test_${testIndex}_${input.name}_valid : test_${testIndex}_${input.name}_valid_t := initialize_test_${testIndex}_${input.name}_valid;
       |""".stripMargin
  }

  def vhdlStatements(testIndex: Int, input: Param): String = {
    s"""proc_input_${testIndex}_${input.name}: process
       |begin
       |    ${input.name}_data <= (others => 'Z');
       |    ${input.name}_valid <= 'Z';
       |    wait until rising_edge(clk) and test_${testIndex}_started;
       |    for i in 0 to ${this.len - 1} loop
       |        -- It is possible for the design to finish computing its outputs before
       |        -- all the inputs are provided (e.g., consider StmTake).
       |        -- If so, we want to get out of here and assign 'Z' to
       |        -- ${input.name}_data to avoid having multiple drivers.
       |        exit when test_${testIndex}_done;
       |        ${input.name}_data  <= test_${testIndex}_${input.name}_data(i);
       |        ${input.name}_valid <= test_${testIndex}_${input.name}_valid(i);
       |        wait until rising_edge(clk) and
       |        -- If the input is valid, don't move on until the DUT has accepted it
       |            ((test_${testIndex}_${input.name}_valid(i) /= '1') or (${input.name}_ready = '1'));
       |    end loop;
       |    ${input.name}_data <= (others => 'Z');
       |    ${input.name}_valid <= 'Z';
       |    wait;
       |end process proc_input_${testIndex}_${input.name};
       |""".stripMargin
  }
}

/** A sequence of inputs to provide directly in the testbench source code.
  *
  * @param f
  *   a function which computes the element at the given index in the sequence.
  */
// TODO! Use a Scala Stream instead of this bootleg version
case class DirectTestInput(f: Int => Option[Expr], elemTyp: Type, len: Int)
    extends TestInput {
  def elements: Iterator[Option[Expr]] = {
    Stream.from(0).take(len).map(f).iterator
  }

  override def vhdlFunctionDeclarations(
      testIndex: Int,
      input: Param
  ): String = {
    val dataAndValid = (0 until this.len).map(i => (f(i), i));
    {
      val statements = dataAndValid
        .map({
          case (None, i) =>
            s"result($i) := (others => 'X');"
          case (Some(x), i) =>
            val xVhdl = VhdlGenerator.valueToStdLogicVector(x)
            s"result($i) := $xVhdl;"
        })
        .mkString("\n")
      s"""function initialize_test_${testIndex}_${input.name}_data return test_${testIndex}_${input.name}_data_t is
         |    variable result : test_${testIndex}_${input.name}_data_t;
         |begin
         |${indent(statements)}
         |    return result;
         |end function initialize_test_${testIndex}_${input.name}_data;
         |""".stripMargin
    } + "\n" + {
      val allValid = dataAndValid.forall({ case (d, _) => d.nonEmpty })
      val statements = if (allValid) {
        "result := (others => '1');"
      } else {
        dataAndValid
          .map({
            case (None, i)    => s"result($i) := '0';"
            case (Some(_), i) => s"result($i) := '1';"
          })
          .mkString("\n")
      }
      s"""function initialize_test_${testIndex}_${input.name}_valid return test_${testIndex}_${input.name}_valid_t is
         |    variable result : test_${testIndex}_${input.name}_valid_t;
         |begin
         |${indent(statements)}
         |    return result;
         |end function initialize_test_${testIndex}_${input.name}_valid;
         |""".stripMargin
    }
  }
}

object DirectTestInput {
  def apply(elems: Seq[Option[Expr]]): DirectTestInput = {
    DirectTestInput(
      (i: Int) => elems(i),
      elemTyp = elems.flatten.head.tchk().typ,
      len = elems.length
    )
  }
}

/** A sequence of inputs to read from files.
  *
  * @param data
  *   the full path to the file containing the values for the `data` signal.
  * @param valid
  *   the full path to the file containing the values for the `valid` signal.
  * @param dir
  *   the path of the VHDL project directory.
  */
case class TestInputFromFiles(
    data: Path,
    valid: Path,
    dir: Path,
    elemTyp: Type,
    len: Int
) extends TestInput {

  override def vhdlFunctionDeclarations(
      testIndex: Int,
      input: Param
  ): String = {
    {
      val bytesPerRow = Binary.paddedBitWidth(this.elemTyp) / 8
      val bitwidth = VhdlType(this.elemTyp).bitWidth
      s"""impure function initialize_test_${testIndex}_${input.name}_data return test_${testIndex}_${input.name}_data_t is
         |    file     f      : binary_file;
         |    variable c      : character;
         |    variable row    : std_logic_vector(${bitwidth - 1} downto 0);
         |    variable msb    : integer range -1 to ${8 * bytesPerRow - 1};
         |    variable result : test_${testIndex}_${input.name}_data_t;
         |begin
         |    file_open(f, "${this.data.relativeTo(this.dir)}");
         |    for i in 0 to ${this.len - 1} loop
         |        msb := ${8 * bytesPerRow - 1};
         |        while msb >= 7 loop
         |            read(f, c);
         |            row(msb downto msb-7) := std_logic_vector(to_unsigned(character'pos(c), 8));
         |            msb := msb - 8;
         |        end loop;
         |        result(i) := row;
         |    end loop;
         |    file_close(f);
         |    return result;
         |end function initialize_test_${testIndex}_${input.name}_data;
         |""".stripMargin
    } + "\n" + {
      s"""impure function initialize_test_${testIndex}_${input.name}_valid return test_${testIndex}_${input.name}_valid_t is
         |    file     f      : binary_file;
         |    variable c      : character;
         |    variable byte   : std_logic_vector(7 downto 0);
         |    variable result : test_${testIndex}_${input.name}_valid_t;
         |begin
         |    file_open(f, "${this.valid.relativeTo(this.dir)}");
         |    for i in 0 to ${this.len - 1} loop
         |        read(f, c);
         |        byte := std_logic_vector(to_unsigned(character'pos(c), 8));
         |        result(i) := byte(0);
         |    end loop;
         |    file_close(f);
         |    return result;
         |end function initialize_test_${testIndex}_${input.name}_valid;
         |""".stripMargin
    }
  }
}
