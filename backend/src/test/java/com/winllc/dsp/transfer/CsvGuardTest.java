package com.winllc.dsp.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * P2-ENT-06: the formula guard holds for a spreadsheet that splits cells where this writer did not,
 * at a semicolon (the list separator of many locales), a tab or a line break, and that does not
 * honour the quotes around the value. What is exported imports unchanged.
 */
class CsvGuardTest {
  /**
   * What a reader that splits at semicolons, tabs and line breaks takes for cells, before the quotes
   * a cell with a comma, a quote or a line break is wrapped in (those only add quotes, which start
   * no formula). Such a reader does not split at commas; one that does finds the quote at the start
   * of its cell and honours it, so the cell is the whole value.
   */
  private static List<String> stretches(String guarded) {
    return List.of(guarded.split("[;\\t\\r\\n]", -1));
  }

  @Test
  void textAfterASemicolonATabOrALineBreakIsGuardedToo() {
    assertThat(Csv.cell("x;=1+1;")).isEqualTo("x;'=1+1;");
    assertThat(Csv.cell("x\t=1+1")).isEqualTo("x\t'=1+1");
    assertThat(Csv.cell("a; +cmd|' /C calc'!A0")).isEqualTo("a;' +cmd|' /C calc'!A0");
    // A line of a quoted cell is a row of its own to a reader that takes the quote for text.
    assertThat(Csv.cell("note\n=HYPERLINK(\"http://x\")")).isEqualTo("\"note\n'=HYPERLINK(\"\"http://x\"\")\"");
    assertThat(Csv.cell("a\r\n@SUM(1)")).isEqualTo("\"a\r\n'@SUM(1)\"");
    // The start of the cell, as before.
    assertThat(Csv.cell("=1+1")).isEqualTo("'=1+1");
    assertThat(Csv.cell("\t=1+1")).isEqualTo("'\t'=1+1");
  }

  @Test
  void whatIsNotAFormulaIsWrittenAsItIs() {
    for (String plain : List.of("x;y", "a;b;c", "-5", "x;-5;y", "x; 3.5", "cn=Ann;ou=People", "tab\there", "a;'quoted'", "semi;", ";", "o'neil;x")) {
      assertThat(Csv.cell(plain)).as(plain).isEqualTo(plain);
    }
  }

  @Test
  void anExportedValueImportsUnchanged() {
    for (String value : List.of("x;=1+1;", "x\t=1+1", "\t=1+1", " \t=1", "a\n- first\n- second", "'=x", "''=x", "a;'=b", "a;''-b", "=a;=b;=c",
        "\r=1", "a\r\n\r\n@x", ";;;=", "';=1", "'", "';", "-", "x;-", "x;-5", "'\t'=1")) {
      assertThat(Csv.unguard(Csv.guard(value))).as(value).isEqualTo(value);
    }
  }

  /** No value, however it is put together, leaves a formula at the start of anything a reader may take for a cell. */
  @Test
  void noValueLeavesAFormulaWhereAReaderMayStartACell() {
    char[] alphabet = {'=', '+', '-', '@', '\'', ';', '\t', '\n', '\r', ',', '"', ' ', 'a', '1', '.', '|'};
    Random random = new Random(20261223);
    for (int n = 0; n < 200_000; n++) {
      StringBuilder b = new StringBuilder();
      int length = random.nextInt(9);
      for (int i = 0; i < length; i++) b.append(alphabet[random.nextInt(alphabet.length)]);
      String value = b.toString();
      String guarded = Csv.guard(value);
      assertThat(Csv.unguard(guarded)).as("round trip of [%s]", value).isEqualTo(value);
      assertThat(Csv.risky(guarded)).as("the cell of [%s]", value).isFalse();
      for (String cell : stretches(guarded)) {
        assertThat(Csv.risky(cell)).as("a cell [%s] of [%s]", cell, value).isFalse();
      }
    }
  }
}
