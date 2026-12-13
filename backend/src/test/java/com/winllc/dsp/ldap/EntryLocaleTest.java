package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.Entry;
import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.util.LocaleIndependenceTest;
import org.junit.jupiter.api.Test;

/** Entries read from the directory don't depend on the server's default language (ENT-15). */
class EntryLocaleTest {
  @Test
  void attributeNamesAndBinaryValuesAreTheSameUnderTurkish() throws Exception {
    LocaleIndependenceTest.underTurkish(() -> {
      Entry e = new Entry("cn=x,dc=example,dc=com");
      e.addAttribute("objectGUID", new byte[] {1, 2, (byte) 0xff});
      e.addAttribute("displayName", "İnci");
      DirectoryEntry entry = LdapDirectory.toEntry(e);
      // Under Turkish, "objectGUID".toLowerCase() is "objectguıd": not the binary attribute, and not found by name.
      assertThat(entry.attributes()).containsOnlyKeys("objectguid", "displayname");
      assertThat(entry.first("objectGUID")).isEqualTo("AQL/");
      assertThat(entry.first("DISPLAYNAME")).isEqualTo("İnci");
    });
  }
}
