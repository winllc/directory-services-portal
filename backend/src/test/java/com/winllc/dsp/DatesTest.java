package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.schema.Schema;
import com.winllc.dsp.ldap.SchemaMapper;
import com.winllc.dsp.schema.SchemaIndex;
import com.winllc.dsp.service.Dates;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/**
 * End dates as directories hold them (ENT-22): a generalized time's date is taken in UTC, where the
 * portal's "today" is; text that only starts like a date is not one; and a date is written back in
 * the form the attribute takes, a generalized time where its syntax is one, even with no current
 * value. Which values are dates is also in the parity fixture (ValidationParityTest).
 */
class DatesTest {
  static final LocalDate D = LocalDate.of(2027, 3, 1);

  @Test
  void readsAGeneralizedTimeInUtc() {
    assertThat(Dates.parse("20261231230000-0500")).isEqualTo(LocalDate.of(2027, 1, 1));
    assertThat(Dates.parse("20270101003000+0100")).isEqualTo(LocalDate.of(2026, 12, 31));
    assertThat(Dates.parse("20261231000000Z")).isEqualTo(LocalDate.of(2026, 12, 31));
    assertThat(Dates.parse("20261231000000.0Z")).as("Active Directory's form").isEqualTo(LocalDate.of(2026, 12, 31));
    assertThat(Dates.parse(" 2026-12-31 ")).isEqualTo(LocalDate.of(2026, 12, 31));
    assertThat(Dates.parse("20261231")).isEqualTo(LocalDate.of(2026, 12, 31));
  }

  @Test
  void refusesTextThatOnlyStartsLikeADate() {
    assertThat(Dates.parse("20261231garbage")).isNull();
    assertThat(Dates.parse("20261231000000+05:00")).as("not RFC 4517").isNull();
    assertThat(Dates.parse("20261231240000Z")).isNull();
    assertThat(Dates.parse("2026-02-30")).isNull();
    assertThat(Dates.parse(null)).isNull();
  }

  @Test
  void writesAGeneralizedTimeWhereTheSyntaxIsOne() {
    assertThat(Dates.format(D, null, true)).as("no current value").isEqualTo("20270301000000Z");
    assertThat(Dates.format(D, "", true)).isEqualTo("20270301000000Z");
    assertThat(Dates.format(D, "20261231153000Z", true)).as("a UTC time of day is kept").isEqualTo("20270301153000Z");
    assertThat(Dates.format(D, "20261231230000-0500", true)).as("midnight UTC, so the date reads back").isEqualTo("20270301000000Z");
    assertThat(Dates.format(D, "20261231000000.0Z", true)).isEqualTo("20270301000000.0Z");
    for (String like : new String[] {null, "20261231153000Z", "20261231230000-0500", "20261231000000.0Z"}) {
      assertThat(Dates.parse(Dates.format(D, like, true))).as(like).isEqualTo(D);
    }
  }

  @Test
  void keepsTheFormOfOtherValues() {
    assertThat(Dates.format(D, null, false)).isEqualTo("2027-03-01");
    assertThat(Dates.format(D, "2026-12-31", false)).isEqualTo("2027-03-01");
    assertThat(Dates.format(D, "20261231", false)).isEqualTo("20270301");
    assertThat(Dates.format(D, "20261231120000", false)).isEqualTo("20270301120000");
    assertThat(Dates.format(D, "20261231120000Z", false)).as("a generalized time stays one").isEqualTo("20270301120000Z");
  }

  @Test
  void findsAnAttributesSyntaxThroughItsSuperior() throws Exception {
    SchemaIndex index = new SchemaIndex(SchemaMapper.toSnapshot(Schema.getDefaultStandardSchema(), "cn=schema"));
    assertThat(index.syntax("createTimestamp")).isEqualTo(Dates.GENERALIZED_TIME_SYNTAX);
    assertThat(index.syntax("cn")).as("from name, without its length bound").isEqualTo("1.3.6.1.4.1.1466.115.121.1.15");
    assertThat(index.syntax("noSuchAttribute")).isNull();
  }
}
