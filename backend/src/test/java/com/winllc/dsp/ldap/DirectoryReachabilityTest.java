package com.winllc.dsp.ldap;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.winllc.dsp.config.DirectoryProperties;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * SEC-02 / SEC-04: callers of {@link DirectoryReachability} get an answer within their wait, whatever
 * the directories do, and a directory that does not answer is not asked again by every caller.
 */
class DirectoryReachabilityTest {
  static final String BASE = "dc=example,dc=com";
  static final Duration WAIT = Duration.ofMillis(300);
  static final Duration LONG = Duration.ofSeconds(30);

  final List<InMemoryDirectoryServer> servers = new ArrayList<>();
  final List<LdapDirectory> pools = new ArrayList<>();
  final DirectoryReachability reachability = new DirectoryReachability();

  /** Root DSE reads seen while armed; they wait for {@link #release} and then fail or succeed. */
  static final class Gate extends InMemoryOperationInterceptor {
    final AtomicInteger pings = new AtomicInteger();
    final CountDownLatch release = new CountDownLatch(1);
    volatile boolean armed;
    volatile boolean failAfterRelease;

    @Override
    public void processSearchRequest(InMemoryInterceptedSearchRequest request) throws LDAPException {
      if (!armed || !request.getRequest().getBaseDN().isEmpty()) return;
      pings.incrementAndGet();
      try {
        release.await(20, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (failAfterRelease) throw new LDAPException(ResultCode.UNAVAILABLE, "directory is down");
    }
  }

  @AfterEach
  void stop() {
    reachability.stop();
    pools.forEach(LdapDirectory::close);
    servers.forEach(s -> s.shutDown(true));
  }

  Directories.Directory directory(int index, String id, Gate gate) throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE);
    config.addAdditionalBindCredentials("cn=admin", "secret");
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("ldap", InetAddress.getLoopbackAddress(), 0, null));
    if (gate != null) config.addInMemoryOperationInterceptor(gate);
    InMemoryDirectoryServer s = new InMemoryDirectoryServer(config);
    s.add("dn: " + BASE, "objectClass: top", "objectClass: domain", "dc: example");
    s.startListening();
    servers.add(s);
    DirectoryProperties p = new DirectoryProperties();
    p.setId(id);
    p.setUrls(List.of("ldap://127.0.0.1:" + s.getListenPort()));
    p.setBaseDn(BASE);
    LdapDirectory ldap = new LdapDirectory(new LdapDirectory.Settings(id, p.urlList(), false, "cn=admin", "secret", false, true, 20_000, 2));
    pools.add(ldap);
    ldap.ping(); // the pool is up before the gate is armed
    return new Directories.Directory(index, p, ldap, null);
  }

  @Test
  void aDirectoryThatNeverAnswersIsReportedWithinTheWaitAndAskedOnlyOnce() throws Exception {
    Gate gate = new Gate();
    Directories.Directory healthy = directory(0, "corp", null);
    Directories.Directory silent = directory(1, "lab", gate);
    gate.armed = true;
    try {
      long start = System.nanoTime();
      Map<Directories.Directory, DirectoryReachability.Result> first = reachability.check(List.of(healthy, silent), WAIT, Duration.ZERO, LONG);
      long tookMs = (System.nanoTime() - start) / 1_000_000;
      assertThat(tookMs).isLessThan(2_000);
      assertThat(first.get(healthy).up()).isTrue();
      assertThat(first.get(silent).up()).isFalse();
      assertThat(first.get(silent).error()).contains("No answer within 300 ms");

      // The ping is still running: later callers neither wait for it again nor start another.
      // Timed together, not one by one: a single call held up by the machine (a collection, a busy
      // runner) says nothing, and callers that each waited would take 20 x 300 ms.
      long t = System.nanoTime();
      for (int i = 0; i < 20; i++) {
        assertThat(reachability.check(silent, WAIT, Duration.ZERO, LONG).up()).isFalse();
      }
      assertThat((System.nanoTime() - t) / 1_000_000).as("20 calls while the ping runs, ms").isLessThan(3_000);
      assertThat(gate.pings.get()).isEqualTo(1);
    } finally {
      gate.release.countDown();
    }
  }

  @Test
  void aFailureIsReusedForItsTimeAndASuccessIsCheckedEachTimeWhenAskedTo() throws Exception {
    Gate gate = new Gate();
    gate.failAfterRelease = true;
    gate.release.countDown();
    Directories.Directory lab = directory(0, "lab", gate);
    gate.armed = true;

    DirectoryReachability.Result down = reachability.check(lab, Duration.ofSeconds(5), Duration.ZERO, LONG);
    assertThat(down.up()).isFalse();
    assertThat(down.error()).contains("directory is down");
    // (The pool itself may retry a failed read once on a new connection: count from here.)
    int asked = gate.pings.get();
    for (int i = 0; i < 5; i++) assertThat(reachability.check(lab, Duration.ofSeconds(5), Duration.ZERO, LONG).up()).isFalse();
    assertThat(gate.pings.get()).isEqualTo(asked);

    // Back up: once the failure is forgotten, each check asks again (reuseUp zero).
    gate.failAfterRelease = false;
    reachability.forget();
    for (int i = 0; i < 3; i++) assertThat(reachability.check(lab, Duration.ofSeconds(5), Duration.ZERO, LONG).up()).isTrue();
    assertThat(gate.pings.get()).isEqualTo(asked + 3);
    // A success reused for its time is not asked again.
    for (int i = 0; i < 3; i++) assertThat(reachability.check(lab, Duration.ofSeconds(5), LONG, LONG).up()).isTrue();
    assertThat(gate.pings.get()).isEqualTo(asked + 3);
  }
}
