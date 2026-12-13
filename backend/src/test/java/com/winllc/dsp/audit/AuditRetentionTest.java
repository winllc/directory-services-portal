package com.winllc.dsp.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.ClusterLeader;
import com.winllc.dsp.license.Licensing;
import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * The audit chain against clocks that jump and outputs that stop (AUD-10, AUD-11): verification
 * while events are appended, retention past an event stamped ahead of its time, the month file of
 * such an event, and a retention that has to keep old events saying so.
 */
class AuditRetentionTest {
  @TempDir Path dir;

  static String at(Instant t) {
    return AuditLog.TIME.format(t);
  }

  static Instant daysAgo(int days) {
    return Instant.now().minus(Duration.ofDays(days));
  }

  /** A store that appends one more event right after each scan oldest first: what another request does meanwhile. */
  static class Busy extends FileAuditStore {
    boolean appendAfterScan;

    Busy(Path dir) {
      super(dir);
    }

    @Override
    public void scanOldestFirst(Visitor visitor) {
      super.scanOldestFirst(visitor);
      if (!appendAfterScan) return;
      try {
        append(AuditChainTest.event("auth.login", at(Instant.now())), null);
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }
  }

  @Test
  void anEventAppendedWhileTheChainIsVerifiedIsNotABreak() throws Exception {
    Busy store = new Busy(dir);
    for (int i = 0; i < 5; i++) store.append(AuditChainTest.event("auth.login", at(Instant.now())), null);
    store.appendAfterScan = true;
    AuditStore.Verification v = store.verify();
    assertThat(v.problem()).isNull();
    assertThat(v.intact()).isTrue();
    assertThat(v.lastSeq()).isEqualTo(5);
    store.appendAfterScan = false;
    assertThat(store.verify().lastSeq()).isEqualTo(6);
  }

  @Test
  void retentionGoesPastAnEventStampedAheadOfItsTime() throws Exception {
    AuditStore store = new FileAuditStore(dir);
    store.append(AuditChainTest.event("auth.login", at(daysAgo(100))), null); // 1
    store.append(AuditChainTest.event("auth.login", at(daysAgo(-400))), null); // 2: the clock was a year ahead
    store.append(AuditChainTest.event("auth.login", at(daysAgo(99))), null); // 3: and was put right
    store.append(AuditChainTest.event("auth.login", at(daysAgo(98))), null); // 4
    store.append(AuditChainTest.event("auth.login", at(Instant.now())), null); // 5
    String cut = at(daysAgo(30));

    AuditStore.Pruned p = store.prune(s -> s.time().compareTo(cut) < 0);
    assertThat(p.count()).isEqualTo(4);
    assertThat(p.fromSeq()).isEqualTo(1);
    assertThat(p.toSeq()).isEqualTo(4);
    assertThat(store.readAfter(0, 10)).extracting(AuditStore.Stored::seq).containsExactly(5L);
    assertThat(store.verify().intact()).isTrue();
  }

  @Test
  void retentionStillStopsAtTheFirstEventAnOutputHasNotDelivered() throws Exception {
    AuditStore store = new FileAuditStore(dir);
    for (int i = 0; i < 4; i++) store.append(AuditChainTest.event("auth.login", at(daysAgo(100 - i))), null);
    store.append(AuditChainTest.event("auth.login", at(Instant.now())), null);
    String cut = at(daysAgo(30));
    AuditStore.Pruned p = store.prune(s -> s.seq() <= 2 && s.time().compareTo(cut) < 0);
    assertThat(p.toSeq()).isEqualTo(2);
    assertThat(store.readAfter(0, 10)).extracting(AuditStore.Stored::seq).containsExactly(3L, 4L, 5L);
  }

  @Test
  void anEventStampedYearsAheadIsFiledNoLaterThanNextMonth() throws Exception {
    AuditStore store = new FileAuditStore(dir);
    store.append(AuditChainTest.event("auth.login", "2099-01-01T00:00:00.000Z"), null);
    store.append(AuditChainTest.event("auth.login", at(Instant.now())), null);
    YearMonth next = YearMonth.now(ZoneOffset.UTC).plusMonths(1);
    assertThat(dir.resolve("audit-2099-01.jsonl")).doesNotExist();
    assertThat(dir.resolve(String.format(Locale.ROOT, "audit-%04d-%02d.jsonl", next.getYear(), next.getMonthValue()))).exists();
    assertThat(store.readAfter(0, 10)).extracting(AuditStore.Stored::seq).containsExactly(1L, 2L);
    assertThat(store.verify().intact()).isTrue();
  }

  /**
   * The audit log, its delivery (syslog to a port nobody reads, never started: it delivers nothing)
   * and retention. The outputs are a stand-in: a real {@code AuditOutputs} reconfigures the JVM-wide
   * {@code ens.audit} logger, which the Spring test contexts in this JVM write their audit file with.
   */
  private AuditLifecycle lifecycle(AuditLog audit, AuditProperties props) {
    StaticListableBeanFactory none = new StaticListableBeanFactory();
    AuditDelivery delivery = new AuditDelivery(audit, props, Mockito.mock(AuditOutputs.class), AuditChainTest.MAPPER,
        none.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class), Cluster.standalone(),
        new ClusterLeader(none.getBeanProvider(com.winllc.dsp.cluster.DatabaseConnections.class), Cluster.standalone()));
    return new AuditLifecycle(audit, delivery, props, none.getBeanProvider(Licensing.class), Cluster.standalone());
  }

  private static List<String> lines(AuditStore store, String action) {
    List<String> out = new ArrayList<>();
    store.scanOldestFirst(s -> {
      if (s.line().contains(",\"action\":\"" + action + "\",")) out.add(s.line());
      return true;
    });
    return out;
  }

  @Test
  void retentionThatHasToKeepOldEventsSaysWhy() throws Exception {
    Path auditDir = Files.createDirectories(dir.resolve("audit"));
    AuditLog audit = AuditChainTest.newLog(auditDir);
    for (int i = 0; i < 3; i++) audit.store().append(AuditChainTest.event("auth.login", at(daysAgo(100 - i))), null);
    AuditProperties props = new AuditProperties();
    props.setRetentionDays(30);
    int port;
    try (DatagramSocket s = new DatagramSocket()) {
      port = s.getLocalPort();
    }
    props.getSyslog().setHost("127.0.0.1");
    props.getSyslog().setPort(port);
    props.getSyslog().setProtocol("udp");

    AuditStore.Pruned p = lifecycle(audit, props).prune(daysAgo(30));
    assertThat(p.count()).isZero();
    List<String> blocked = lines(audit.store(), "audit.retention-blocked");
    assertThat(blocked).hasSize(1);
    assertThat(blocked.get(0)).contains("\"outcome\":\"failure\"").contains("\"oldestSeq\":1").contains("\"outputsBehind\":\"syslog\"");
  }

  @Test
  void retentionThatKeepsNothingOldSaysNothing() throws Exception {
    Path auditDir = Files.createDirectories(dir.resolve("audit"));
    AuditLog audit = AuditChainTest.newLog(auditDir);
    for (int i = 0; i < 3; i++) audit.store().append(AuditChainTest.event("auth.login", at(daysAgo(100 - i))), null);
    audit.store().append(AuditChainTest.event("auth.login", at(daysAgo(-400))), null); // ahead, and the newest before the prune
    AuditProperties props = new AuditProperties();
    props.setRetentionDays(30);

    AuditStore.Pruned p = lifecycle(audit, props).prune(daysAgo(30));
    assertThat(p.count()).isEqualTo(3);
    assertThat(lines(audit.store(), "audit.retention-blocked")).isEmpty();
    assertThat(lines(audit.store(), "audit.pruned")).hasSize(1);
  }
}
