package mhir.gen.vhdl.test

import mhir.debug.indent
import mhir.gen.vhdl.ir.FlatPipeline
import mhir.gen.vhdl.{VhdlGeneratorOptions, VhdlType}
import mhir.ir._

case class Testbench(io: TestSuiteIO) {

  def toVhdl(options: VhdlGeneratorOptions): String = {
    // TODO: Add back the data_t signal?
    val testCaseDeclarations = this.io.tests.zipWithIndex
      .map({ case (t, i) => t.vhdlDeclarations(i) })
      .mkString("\n\n")
    val testCaseStatements = this.io.tests.zipWithIndex
      .map({ case (t, i) => t.vhdlStatements(i) })
      .mkString("\n\n")
    s"""library IEEE;
       |use IEEE.std_logic_1164.all;
       |use IEEE.numeric_std.all;
       |use std.textio.all;
       |
       |library ${options.library};
       |use ${options.library}.typedefs.all;
       |use ${options.library}.conversions.all;
       |
       |entity testbench is
       |    -- empty
       |end testbench;
       |
       |architecture tb of testbench is
       |
       |    signal test_done : boolean := false;
       |
       |${indent(this.binaryFileDeclaration(options))}
       |
       |${indent(this.toStringDeclarations())}
       |
       |${indent(this.clockGeneratorDeclarations())}
       |
       |${indent(this.stopwatchDeclarations())}
       |
       |${indent(this.designUnderTestDeclarations(options))}
       |
       |${indent(testCaseDeclarations)}
       |
       |begin
       |
       |${indent(this.designUnderTestInstantiation(options))}
       |
       |${indent(this.clockGeneratorProcess())}
       |
       |${indent(this.stopwatchProcess())}
       |
       |${indent(testCaseStatements)}
       |
       |${indent(this.mainProcess())}
       |end tb;
       |""".stripMargin
  }

  private def binaryFileDeclaration(options: VhdlGeneratorOptions): String = {
    if (options.handshake) {
      "type binary_file is file of character;"
    } else {
      ""
    }
  }

  private def designUnderTestDeclarations(
      options: VhdlGeneratorOptions
  ): String = {
    // TODO: Use the custom types instead of std_logic_vector for the data field?
    //       Easier debugging without needing to declare a separate signal!
    val signals = Seq(
      "signal clk: std_logic := '1';",
      "signal reset: std_logic := '0';"
    ) ++ {
      val elemTypVhdl = VhdlType(this.io.outElemTyp).toStdLogicVec.vhdlName
      if (options.handshake) {
        Seq(
          s"signal data  : $elemTypVhdl;",
          s"signal valid : std_logic;",
          s"signal ready : std_logic;"
        )
      } else {
        Seq(
          s"signal   data  : $elemTypVhdl;",
          s"constant valid : std_logic := '1';",
          s"signal   ready : std_logic; -- unused, but defining it simplifies the testbench generator"
        )
      }
    } ++ this.io.params.flatMap({ x =>
      val TyStm(elemTyp, _) = x.typ
      val elemTypVhdl = VhdlType(elemTyp).toStdLogicVec.vhdlName
      if (options.handshake) {
        Seq(
          s"signal ${x.name}_data  : $elemTypVhdl;",
          s"signal ${x.name}_valid : std_logic;",
          s"signal ${x.name}_ready : std_logic;"
        )
      } else {
        Seq(
          s"signal   ${x.name}_data  : $elemTypVhdl;",
          s"signal   ${x.name}_valid : std_logic; -- unused, but defining it simplifies the testbench generator",
          s"constant ${x.name}_ready : std_logic := '1';"
        )
      }
    })
    signals.mkString("\n")
  }

  private def designUnderTestInstantiation(
      options: VhdlGeneratorOptions
  ): String = {
    val assignments = (Seq(
      s"${options.clock} => clk",
      s"${options.reset} => reset"
    ) ++ (
      if (options.handshake) {
        Seq(
          s"${FlatPipeline.topData(options)} => data",
          s"${FlatPipeline.topValid(options)} => valid",
          s"${FlatPipeline.topReady(options)} => ready"
        )
      } else {
        Seq(
          s"${FlatPipeline.topData(options)} => data"
        )
      }
    ) ++ (
      if (options.handshake) {
        this.io.params
          .flatMap(x =>
            Seq(s"${x.name}_data", s"${x.name}_valid", s"${x.name}_ready")
          )
          .map(x => s"$x => $x")
      } else {
        this.io.params.map(x => s"${x.name} => ${x.name}_data")
      }
    )).mkString(", ")
    s"DUT : entity ${options.library}.${options.topName} port map($assignments);"
  }

  private def toStringDeclarations(): String = {
    s"""function to_hex_string(x: std_logic_vector) return string is
       |    constant STR_LEN: natural := (x'length + 3) / 4;
       |    variable nibble: std_logic_vector(3 downto 0);
       |    variable result: string(1 to STR_LEN);
       |begin
       |    for i in 1 to STR_LEN loop
       |        -- EXAMPLE: x'length = 6
       |        -- When i = 1:
       |        --   nibble(3) := 0
       |        --   nibble(2) := 0
       |        --   nibble(1) := x(5)
       |        --   nibble(0) := x(4)
       |        -- When i = 2:
       |        --   nibble(3) := x(3)
       |        --   nibble(2) := x(2)
       |        --   nibble(1) := x(1)
       |        --   nibble(0) := x(0)
       |        for j in 0 to 3 loop
       |            if j + 4 * (STR_LEN - i) < x'length then
       |                nibble(j) := x(j + 4 * (STR_LEN - i));
       |            else
       |                nibble(j) := '0';
       |            end if;
       |        end loop;
       |        case nibble is
       |            when "0000" => result(i) := '0';
       |            when "0001" => result(i) := '1';
       |            when "0010" => result(i) := '2';
       |            when "0011" => result(i) := '3';
       |            when "0100" => result(i) := '4';
       |            when "0101" => result(i) := '5';
       |            when "0110" => result(i) := '6';
       |            when "0111" => result(i) := '7';
       |            when "1000" => result(i) := '8';
       |            when "1001" => result(i) := '9';
       |            when "1010" => result(i) := 'a';
       |            when "1011" => result(i) := 'b';
       |            when "1100" => result(i) := 'c';
       |            when "1101" => result(i) := 'd';
       |            when "1110" => result(i) := 'e';
       |            when "1111" => result(i) := 'f';
       |            when others => result(i) := '?';
       |        end case;
       |    end loop;
       |    return result;
       |end function to_hex_string;
       |""".stripMargin.stripTrailing
  }

  private def clockGeneratorDeclarations(): String = {
    s"""constant CLK_CYCLE: time := 20 ns;
       |""".stripMargin.stripTrailing
  }

  private def clockGeneratorProcess(): String = {
    s"""-- Generate clock signal
       |proc_clock_gen: process
       |begin
       |    if test_done then
       |        -- Stop generating the clock signal, which will cause the whole
       |        -- testbench to halt
       |        wait;
       |    end if;
       |    wait for CLK_CYCLE / 2;
       |    clk <= not clk;
       |end process proc_clock_gen;
       |""".stripMargin.stripTrailing
  }

  private def stopwatchDeclarations(): String = {
    s"""signal t: natural;
       |""".stripMargin.stripTrailing
  }

  private def stopwatchProcess(): String = {
    s"""-- Keep track of time
       |proc_stopwatch: process
       |    variable stopwatch_started : boolean := false;
       |begin
       |    wait until rising_edge(clk);
       |    if stopwatch_started then
       |        t <= t + 1;
       |    elsif test_0_started then
       |        t <= 0;
       |        stopwatch_started := true;
       |    end if;
       |end process proc_stopwatch;
       |""".stripMargin.stripTrailing
  }

  private def mainProcess(): String = {
    val testProcedureDefinitions = this.io.tests.zipWithIndex
      .map({ case (t, i) => t.vhdlProcedureDeclaration(i) })
      .mkString("\n")
    val testProcedureCalls =
      this.io.tests.indices.map(i => s"run_test_$i;").mkString("\n")
    s"""main : process
       |${indent(testProcedureDefinitions)}
       |begin
       |${indent(testProcedureCalls)}
       |    test_done <= true;
       |    report "Test done." severity NOTE;
       |    wait;
       |end process;
       |""".stripMargin
  }
}
