package com.winllc.dsp.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AddressBlocksTest {
  @Test
  void ipv4AddressesAreKeyedByTheirSlash24() {
    assertThat(AddressBlocks.of("10.1.2.3")).isEqualTo("10.1.2.0/24");
    assertThat(AddressBlocks.of("10.1.2.254")).isEqualTo("10.1.2.0/24");
    assertThat(AddressBlocks.of(" 192.168.0.1 ")).isEqualTo("192.168.0.0/24");
  }

  @Test
  void ipv6AddressesAreKeyedByTheirSlash64() {
    assertThat(AddressBlocks.of("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).isEqualTo("2001:db8:1:2:0:0:0:0/64");
    assertThat(AddressBlocks.of("2001:db8:1:2::1")).isEqualTo("2001:db8:1:2:0:0:0:0/64");
    assertThat(AddressBlocks.of("[2001:db8:1:2::1]")).isEqualTo("2001:db8:1:2:0:0:0:0/64");
    assertThat(AddressBlocks.of("fe80::1%eth0")).isEqualTo("fe80:0:0:0:0:0:0:0/64");
    assertThat(AddressBlocks.of("::ffff:10.1.2.3")).isEqualTo("10.1.2.0/24");
  }

  @Test
  void anythingElseIsKeptAsGivenAndNeverLookedUp() {
    assertThat(AddressBlocks.of(null)).isEqualTo("unknown");
    assertThat(AddressBlocks.of("  ")).isEqualTo("unknown");
    assertThat(AddressBlocks.of("proxy.example.invalid")).isEqualTo("proxy.example.invalid");
    assertThat(AddressBlocks.of("not:an:address")).isEqualTo("not:an:address");
    assertThat(AddressBlocks.of("x".repeat(200))).hasSize(64);
  }

  @Test
  void anIpv6BlockWidensToItsSiteAndItsProvider() {
    assertThat(AddressBlocks.widening("2001:db8:1:2:aaaa:bbbb:cccc:dddd"))
        .containsExactly("2001:db8:1:2:0:0:0:0/64", "2001:db8:1:0:0:0:0:0/48", "2001:db8:0:0:0:0:0:0/32");
    assertThat(AddressBlocks.widening("[2001:db8:ffff:ffff::1]"))
        .containsExactly("2001:db8:ffff:ffff:0:0:0:0/64", "2001:db8:ffff:0:0:0:0:0/48", "2001:db8:0:0:0:0:0:0/32");
    // Everything else is its block alone, and still nothing is looked up.
    assertThat(AddressBlocks.widening("10.1.2.3")).containsExactly("10.1.2.0/24");
    assertThat(AddressBlocks.widening("::ffff:10.1.2.3")).containsExactly("10.1.2.0/24");
    assertThat(AddressBlocks.widening(null)).containsExactly("unknown");
    assertThat(AddressBlocks.widening("proxy.example.invalid/64")).containsExactly("proxy.example.invalid/64");
    assertThat(AddressBlocks.widening("not:an:address/64")).containsExactly("not:an:address/64");
  }
}
