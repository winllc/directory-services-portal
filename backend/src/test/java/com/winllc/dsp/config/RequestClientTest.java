package com.winllc.dsp.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Whom a per-client limit counts an address against. */
class RequestClientTest {
  @Test
  void anIpv4AddressIsItsOwnKeyAndAnIpv6AddressSharesItsSlash64() {
    assertThat(RequestClient.limitKey("192.0.2.10")).isEqualTo("192.0.2.10");
    assertThat(RequestClient.limitKey("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).isEqualTo(RequestClient.limitKey("2001:db8:1:2::1")).endsWith("/64");
    assertThat(RequestClient.limitKey("[2001:db8:1:2::9]")).isEqualTo(RequestClient.limitKey("2001:db8:1:2::1"));
    assertThat(RequestClient.limitKey((String) null)).isEqualTo("unknown");
  }

  /**
   * An IPv4 client reported in its IPv6 form (a proxy with one socket for both families) is the
   * same client as in its dotted form: it was counted with the whole /24 it is in.
   */
  @Test
  void anIpv4MappedAddressIsThatIpv4Address() {
    assertThat(RequestClient.limitKey("::ffff:192.0.2.10")).isEqualTo("192.0.2.10");
    assertThat(RequestClient.limitKey("[::ffff:192.0.2.10]")).isEqualTo("192.0.2.10");
    assertThat(RequestClient.limitKey("::FFFF:192.0.2.11")).isEqualTo("192.0.2.11").isNotEqualTo(RequestClient.limitKey("::ffff:192.0.2.10"));
    // Nothing that is not a literal is looked up.
    assertThat(RequestClient.limitKey("host.example:1")).isEqualTo("host.example:1");
  }
}
