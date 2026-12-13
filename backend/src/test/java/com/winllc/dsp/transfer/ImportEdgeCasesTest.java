package com.winllc.dsp.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Edge cases of reading CSV and LDIF files for import (ENT-21). */
class ImportEdgeCasesTest {
  static FormField field(String attribute, boolean multi) {
    return new FormField("f-" + attribute, attribute, attribute, null, "text", multi, false, false, false, null, null, null, null, null, null,
        null, null);
  }

  static final FormDefinition FORM = new FormDefinition("form-x", "X", null, List.of("device"), "cn",
      List.of(field("cn", false), field("description", true), field("serialNumber", false)), null, null);

  static List<List<String>> cells(String csv) {
    return Csv.parse(csv, 100, new boolean[1]).stream().map(Csv.Record::cells).toList();
  }

  @Test
  void aQuoteInsideAnUnquotedCellIsPartOfTheValue() {
    // Before, the quote opened a quoted cell: the comma and the rest of the file became one cell.
    assertThat(cells("cn,serialNumber\r\nLT-1,SN\"2,x\r\nLT-2,SN-3\r\n"))
        .containsExactly(List.of("cn", "serialNumber"), List.of("LT-1", "SN\"2", "x"), List.of("LT-2", "SN-3"));
    // A quoted cell is still one, also after spaces, and doubled quotes inside it are one.
    assertThat(cells(" \"a,b\",\"say \"\"hi\"\"\"\n")).containsExactly(List.of(" a,b", "say \"hi\""));
  }

  @Test
  void aCarriageReturnAloneEndsALine() {
    // Files saved by older Mac software end lines with CR alone; before, the CRs were dropped and the lines ran together.
    assertThat(cells("cn,serialNumber\rLT-1,SN-1\rLT-2,SN-2\r")).containsExactly(List.of("cn", "serialNumber"), List.of("LT-1", "SN-1"),
        List.of("LT-2", "SN-2"));
    assertThat(cells("a\r\nb\n")).containsExactly(List.of("a"), List.of("b"));
    // Inside a quoted cell a line break stays part of the value.
    assertThat(cells("\"x\ry\",z\r\n")).containsExactly(List.of("x\ry", "z"));
  }

  @Test
  void aTrailingCommaIsNotAnError() {
    List<EntryTransfer.Row> rows = EntryTransfer.parseCsv(FORM, "cn,serialNumber\r\nLT-1,SN-1,\r\nLT-2,SN-2,,\r\nLT-3,SN-3,oops\r\n", 100);
    assertThat(rows.get(0).error()).isNull();
    assertThat(rows.get(0).values()).isEqualTo(Map.of("cn", "LT-1", "serialNumber", "SN-1"));
    assertThat(rows.get(1).error()).isNull();
    // A value past the header is still refused.
    assertThat(rows.get(2).error()).contains("more cells than the header");
  }

  @Test
  void attributesWithOptionsDontOverwriteTheAttribute() {
    String ldif = """
        dn: cn=LT-1,ou=devices,dc=example,dc=com
        objectClass: device
        cn: LT-1
        cn;lang-fr: Portable
        description;lang-fr: Ordinateur
        description: Laptop
        serialNumber: SN-1
        """;
    EntryTransfer.Row row = EntryTransfer.parseLdif(FORM, ldif, 100).get(0);
    assertThat(row.error()).isNull();
    assertThat(row.values()).isEqualTo(Map.of("cn", "LT-1", "description", List.of("Laptop"), "serialNumber", "SN-1"));
    assertThat(row.ignored()).containsExactlyInAnyOrder("cn;lang-fr", "description;lang-fr");
  }
}
