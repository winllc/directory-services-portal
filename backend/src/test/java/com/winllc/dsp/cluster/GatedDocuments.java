package com.winllc.dsp.cluster;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Shared documents kept in memory, for tests of the readers of {@link SharedDocuments}: a call can
 * be made to stall, as a query to a slow or unreachable database would, after it has read its
 * answer (so a stalled read returns what the database held when it was made).
 */
public class GatedDocuments extends SharedDocuments {
  /** The calls that can be stalled. */
  public enum Call { VERSION, GET, UPDATE }

  private final Map<String, Doc> docs = new ConcurrentHashMap<>();
  private final Map<Call, CountDownLatch> gates = new ConcurrentHashMap<>();
  private final Map<Call, CountDownLatch> arrived = new ConcurrentHashMap<>();
  private volatile boolean down;
  public final AtomicInteger versions = new AtomicInteger();
  public final AtomicInteger updates = new AtomicInteger();

  public GatedDocuments(Duration refresh) {
    super(null, null, refresh);
  }

  /** A cluster sharing these documents (no database behind it). */
  public Cluster cluster() {
    StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("jdbc", new JdbcTemplate(), "tx", new TransactionTemplate(),
        "docs", this));
    return new Cluster(beans.getBeanProvider(JdbcTemplate.class), beans.getBeanProvider(TransactionTemplate.class),
        beans.getBeanProvider(SharedDocuments.class), beans.getBeanProvider(net.javacrumbs.shedlock.core.LockProvider.class));
  }

  /** The next calls of this kind stall (after reading) until {@link #open}. */
  public void close(Call call) {
    gates.put(call, new CountDownLatch(1));
    arrived.put(call, new CountDownLatch(1));
  }

  public void open(Call call) {
    CountDownLatch gate = gates.remove(call);
    if (gate != null) gate.countDown();
  }

  /** Waits until a call of this kind is stalled. */
  public void awaitStalled(Call call) throws InterruptedException {
    if (!arrived.get(call).await(5, TimeUnit.SECONDS)) throw new AssertionError("No " + call + " call arrived");
  }

  /** The database is away: every call fails at once, as with no connection to be had, until {@link #up}. */
  public void down() {
    down = true;
  }

  public void up() {
    down = false;
  }

  private void pass(Call call) {
    if (down) throw new IllegalStateException("database unavailable (test)");
    CountDownLatch gate = gates.get(call);
    if (gate == null) return;
    arrived.get(call).countDown();
    try {
      if (!gate.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("gate left closed");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /** Writes a document as another replica would (no call is stalled). */
  public void write(String name, String content, long version) {
    docs.put(name, new Doc(content, version));
  }

  public void remove(String name) {
    docs.remove(name);
  }

  @Override
  public Doc get(String name) {
    Doc d = docs.getOrDefault(name, new Doc(null, 0));
    pass(Call.GET);
    return d;
  }

  @Override
  public long version(String name) {
    versions.incrementAndGet();
    long v = docs.getOrDefault(name, new Doc(null, 0)).version();
    pass(Call.VERSION);
    return v;
  }

  @Override
  public Doc createIfAbsent(String name, String content) {
    return docs.computeIfAbsent(name, k -> new Doc(content, 1));
  }

  @Override
  public synchronized Doc createIfAbsent(String name, String content, String marker, String markerContent) {
    Doc existing = docs.get(name);
    if (existing != null) return existing;
    Doc created = new Doc(content, 1);
    docs.put(name, created);
    docs.putIfAbsent(marker, new Doc(markerContent, 1));
    return created;
  }

  @Override
  public synchronized Doc update(String name, UnaryOperator<String> change) {
    updates.incrementAndGet();
    pass(Call.UPDATE);
    Doc current = docs.getOrDefault(name, new Doc(null, 0));
    String next = change.apply(current.content());
    if (next == null) {
      docs.remove(name);
      return new Doc(null, 0);
    }
    if (next.equals(current.content())) return current;
    Doc written = new Doc(next, current.version() + 1);
    docs.put(name, written);
    return written;
  }
}
