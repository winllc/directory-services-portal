package com.winllc.dsp.sso;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The sign-in request store is bounded, and anonymous starts from one client can't fill it for
 * everyone else: when full, that client's own oldest requests make room.
 */
class SsoStateStoreTest {
  static final Duration LIFETIME = Duration.ofMinutes(5);

  @Test
  void aFloodFromOneClientDisplacesItsOwnRequestsNotOthers() {
    SsoStateStore store = new SsoStateStore(null, 100);
    store.put("alice", "198.51.100.7", "alice", LIFETIME);
    store.put("bob", "2001:db8:1:2::/64", "bob", LIFETIME);
    for (int i = 0; i < 5_000; i++) store.put("flood" + i, "203.0.113.9", "x", LIFETIME);

    assertThat(store.pendingInMemory()).isEqualTo(100);
    // The others' sign-ons in progress are still there, and so are the flood's newest.
    assertThat(store.take("alice")).isEqualTo("alice");
    assertThat(store.take("bob")).isEqualTo("bob");
    assertThat(store.peek("flood4999")).isEqualTo("x");
    assertThat(store.peek("flood0")).isNull();
    // A new client is never refused for room.
    store.put("carol", "192.0.2.44", "carol", LIFETIME);
    store.put("dave", "192.0.2.45", "dave", LIFETIME);
    assertThat(store.peek("carol")).isEqualTo("carol");
    assertThat(store.peek("dave")).isEqualTo("dave");
    assertThat(store.pendingInMemory()).isEqualTo(100);
  }

  @Test
  void whenEveryoneSharesOneAddressTheOldestGoes() {
    // Behind a proxy that hides client addresses: no one is refused; the oldest request makes room.
    SsoStateStore store = new SsoStateStore(null, 3);
    for (String h : new String[] {"a", "b", "c", "d"}) store.put(h, "10.0.0.1", h, LIFETIME);
    assertThat(store.pendingInMemory()).isEqualTo(3);
    assertThat(store.peek("a")).isNull();
    assertThat(store.peek("b")).isEqualTo("b");
    assertThat(store.peek("d")).isEqualTo("d");
  }

  @Test
  void expiredRequestsMakeRoomFirst() {
    SsoStateStore store = new SsoStateStore(null, 3);
    store.put("old", "192.0.2.1", "old", Duration.ofMillis(-1));
    store.put("a", "192.0.2.2", "a", LIFETIME);
    store.put("b", "192.0.2.2", "b", LIFETIME);
    // Full: the expired one goes, not the oldest of the client with the most.
    store.put("c", "192.0.2.3", "c", LIFETIME);
    assertThat(store.pendingInMemory()).isEqualTo(3);
    assertThat(store.peek("a")).isEqualTo("a");
    assertThat(store.peek("c")).isEqualTo("c");
    assertThat(store.take("old")).isNull();
  }

  @Test
  void aRequestIsTakenOnceAndTakingOneMakesRoom() {
    SsoStateStore store = new SsoStateStore(null, 2);
    store.put("a", "192.0.2.1", "a", LIFETIME);
    store.put("b", "192.0.2.1", "b", LIFETIME);
    assertThat(store.take("a")).isEqualTo("a");
    assertThat(store.take("a")).isNull();
    store.put("c", "192.0.2.2", "c", LIFETIME);
    assertThat(store.peek("b")).isEqualTo("b");
    assertThat(store.peek("c")).isEqualTo("c");
  }

  @Test
  void theSweepDropsExpiredRequests() {
    SsoStateStore store = new SsoStateStore(null, 100);
    store.put("old", "192.0.2.1", "x", Duration.ofMillis(-1));
    store.put("new", "192.0.2.1", "y", Duration.ofMinutes(10));
    // Kept for less time than an older request: the sweep finds it all the same.
    store.put("short", "192.0.2.2", "z", Duration.ofMillis(-1));
    store.sweep();
    assertThat(store.pendingInMemory()).isEqualTo(1);
  }

  @Test
  void signInRequestsReadBackButOtherClassesDoNot() {
    // SEC-13: the filter allowed all of java.base and Spring Security; now only what requests hold.
    var oauth = org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest.authorizationCode()
        .authorizationUri("https://idp.example/authorize").clientId("portal").redirectUri("https://portal.example/callback")
        .scopes(java.util.Set.of("openid", "profile")).state("state-1")
        .additionalParameters(Map.of("nonce", "n-1", "code_challenge", "c", "code_challenge_method", "S256"))
        .attributes(Map.of("registration_id", "oidc", "nonce", "n-1", "code_verifier", "v")).build();
    Object back = SsoStateStore.deserialize(SsoStateStore.serialize(new SsoRequests.Pending(oauth, true)));
    assertThat(back).isInstanceOf(SsoRequests.Pending.class);
    var read = (org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest) ((SsoRequests.Pending) back).request();
    assertThat(read.getState()).isEqualTo("state-1");
    assertThat(read.getAttributes()).containsEntry("code_verifier", "v");
    assertThat(read.getScopes()).containsExactlyInAnyOrder("openid", "profile");

    // Classes a gadget chain uses, from java.base and Spring Security, are refused.
    assertThat(SsoStateStore.deserialize(SsoStateStore.serialize(new java.util.PriorityQueue<>(java.util.List.of("a"))))).isNull();
    assertThat(SsoStateStore.deserialize(SsoStateStore.serialize(new java.util.TreeMap<>(Map.of("a", "b"))))).isNull();
    assertThat(SsoStateStore.deserialize(SsoStateStore.serialize(
        new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")))).isNull();
    assertThat(SsoStateStore.deserialize(SsoStateStore.serialize(new SsoRequests.Pending(new java.util.TreeMap<>(Map.of("a", "b")), true))))
        .isNull();
  }
}
