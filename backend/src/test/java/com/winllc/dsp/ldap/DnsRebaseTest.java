package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** {@link Dns#rebase}: where a DN is after an entry at or above it was renamed or moved (P2-GRP-05). */
class DnsRebaseTest {

  static final String B = "dc=example,dc=com";

  @Test
  void theEntryItselfAndTheEntriesBelowItMove() {
    String from = "ou=projects,ou=groups," + B;
    String to = "ou=programs,ou=groups," + B;
    assertThat(Dns.rebase(from, from, to)).isEqualTo(to);
    assertThat(Dns.equal(Dns.rebase("cn=apollo," + from, from, to), "cn=apollo," + to)).isTrue();
    assertThat(Dns.equal(Dns.rebase("cn=crew,cn=apollo," + from, from, to), "cn=crew,cn=apollo," + to)).isTrue();
    // Spelling doesn't matter: case, and the spaces after commas.
    assertThat(Dns.equal(Dns.rebase("CN=Apollo, OU=Projects, OU=Groups, DC=example, DC=com", from, to), "cn=apollo," + to)).isTrue();
    // A move to another parent, of another depth.
    assertThat(Dns.equal(Dns.rebase("cn=apollo," + from, from, "ou=archive," + B), "cn=apollo,ou=archive," + B)).isTrue();
  }

  @Test
  void aNameWithACommaInItStaysOneName() {
    String from = "ou=people," + B;
    String moved = Dns.rebase("cn=Smith\\, John," + from, from, "ou=staff," + B);
    assertThat(Dns.equal(moved, "cn=Smith\\, John,ou=staff," + B)).isTrue();
    assertThat(Dns.rdnValue(moved)).isEqualTo("Smith, John");
  }

  @Test
  void otherEntriesAndWhatIsNotADnAreLeftAlone() {
    String from = "ou=projects,ou=groups," + B;
    String to = "ou=programs,ou=groups," + B;
    assertThat(Dns.rebase("cn=sales,ou=groups," + B, from, to)).isNull();
    // A sibling whose name only starts the same.
    assertThat(Dns.rebase("cn=apollo,ou=projects-old,ou=groups," + B, from, to)).isNull();
    assertThat(Dns.rebase("ou=groups," + B, from, to)).isNull();
    assertThat(Dns.rebase("george", from, to)).isNull();
    assertThat(Dns.rebase("cn=apollo," + from, "not a dn", to)).isNull();
    assertThat(Dns.rebase("cn=apollo," + from, from, "not a dn")).isNull();
  }
}
