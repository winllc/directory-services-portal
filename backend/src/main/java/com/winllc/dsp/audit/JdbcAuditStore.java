package com.winllc.dsp.audit;

import com.winllc.dsp.cluster.Cluster;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The audit store shared by replicas: {@code dsp_audit_event}, one row per event holding exactly
 * the line the file store would write. Appends from every replica form one chain: each takes a
 * transaction-level advisory lock, reads the head, writes the next seq and commits, so seq and
 * prevHash are assigned one at a time cluster-wide. Retention deletes the oldest rows, never the
 * head.
 *
 * <p>On the first start with the database the file store's events (after any legacy migration)
 * are copied in unchanged, so the chain carries on from the same head; the files are left as they
 * were. The copy is made {@value #IMPORT_CHUNK} events per transaction, at startup but after the
 * server answers its liveness probe (see {@link AuditLog#prepare}), and an interrupted copy carries
 * on where it stopped (AUD-13): before, it was one transaction inside startup, so a long history
 * outlasted the startup probe, was killed, rolled back and started over, for ever. While a copy is
 * under way, the import marker says so and no replica appends (each checks the marker under the
 * append lock until it has seen the copy finished): the chain can't fork.
 */
public class JdbcAuditStore extends AuditStore {
  private static final Logger log = LoggerFactory.getLogger(JdbcAuditStore.class);
  static final String LOCK = "dsp-audit-append";
  private static final int PAGE = 1_000;
  /** Events deleted per statement (and transaction) when pruning (AUD-15). */
  static final int PRUNE_CHUNK = 10_000;
  private static final RowMapper<Stored> ROW = (rs, i) -> new Stored(rs.getLong(1), rs.getString(2));

  /** How long an append waits for the cluster-wide lock in the database before it fails (AUD-08). */
  static final String LOCK_TIMEOUT = "5s";
  /** How long an append waits for this replica's earlier appends before it fails (AUD-08). */
  static final Duration QUEUE_TIMEOUT = Duration.ofSeconds(30);

  private final Cluster cluster;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Path dir;
  private volatile Instant lastWriteFailure;
  private final Object appended = new Object();
  /**
   * This replica's appends, one at a time and in arrival order, before they take a connection: the
   * cluster-wide lock lets one append in at a time anyway, and before, every request with an event
   * to write held a pooled connection while it waited for that lock, so a burst of them took the
   * whole pool (shared with sessions) and stalled every request (AUD-08).
   */
  private final ReentrantLock appending = new ReentrantLock(true);

  public JdbcAuditStore(Cluster cluster, Path dir) {
    this.cluster = cluster;
    this.jdbc = cluster.jdbc();
    this.tx = cluster.tx();
    this.dir = dir.toAbsolutePath();
  }

  /**
   * The {@code dsp_document} row recording which local audit chain was imported: its head
   * ({@code seq:hash}), or {@value #IMPORTING} and that head while the copy is under way.
   */
  static final String IMPORT_MARKER = "import/audit";
  /** The import marker's prefix while a copy is under way. */
  static final String IMPORTING = "importing ";
  /** Events copied per transaction when importing the file store (AUD-13). */
  static final int IMPORT_CHUNK = 10_000;
  private static final String INSERT = "INSERT INTO dsp_audit_event (seq, event_month, line) VALUES (?, ?, ?)";

  /** Set once this replica has seen the table hold events and no copy under way: no copy can start after that. */
  private volatile boolean importSettled;
  /** Whether a copy was under way when last checked (for the health details). */
  private volatile boolean importUnderWay;
  /** Progress of a copy made here: events copied, and how many there are. */
  private volatile long importCopied;
  private volatile long importTotal;

  private enum ImportPlan { NONE, START, RESUME }

  /** The {@code dsp_document} row where retention records how far it pruned: {@code seq:hash}. */
  static final String PRUNED_MARKER = "audit/pruned";

  /**
   * Whether this instance's audit files are still to be copied into the database: quick, made at
   * startup so that a conflict stops it at once (see {@link #importFrom}).
   *
   * @throws IllegalStateException as {@link #importFrom}
   */
  public boolean importPending(FileAuditStore files) {
    ImportPlan plan = tx.execute(status -> {
      cluster.lockForTransaction(LOCK);
      return plan(files, false);
    });
    return plan != ImportPlan.NONE;
  }

  /**
   * Copies the file store's events in when the table is still empty (first start with the
   * database), or carries on with a copy that was interrupted, and records which chain it was (the
   * import marker). Returns how many were copied now.
   *
   * @throws IllegalStateException when this instance has local audit events the shared store
   *     doesn't hold (another instance started on the database first, or these files were written
   *     after the import): starting would silently drop them
   */
  public long importFrom(FileAuditStore files) {
    ImportPlan plan = tx.execute(status -> {
      cluster.lockForTransaction(LOCK);
      return plan(files, true);
    });
    if (plan == ImportPlan.NONE) return 0;
    importUnderWay = true;
    String localHead = files.headSeq() + ":" + files.headHash();
    // Interrupted before: what is in the table was copied from these files, in order.
    long after = plan == ImportPlan.RESUME ? headSeq() : 0;
    String lastCopied = after > 0 ? jdbc.queryForObject("SELECT line FROM dsp_audit_event WHERE seq = ?", String.class, after) : null;
    importTotal = Math.max(0, files.headSeq() - after);
    importCopied = 0;
    if (after > 0) log.info("Carrying on with the import of the audit events in {} into the shared database after seq {}", files.dir(), after);
    List<Object[]> chunk = new ArrayList<>();
    long[] copied = {0};
    boolean[] matches = {lastCopied == null};
    files.scanOldestFirst(s -> {
      if (s.seq() < 0) return true;
      if (s.seq() <= after) {
        if (s.seq() == after) matches[0] = s.line().equals(lastCopied);
        return true;
      }
      if (!matches[0]) return false;
      chunk.add(new Object[] {s.seq(), monthOf(s.time()), s.line()});
      if (chunk.size() >= IMPORT_CHUNK) {
        insertChunk(chunk);
        copied[0] += chunk.size();
        importCopied = copied[0];
        chunk.clear();
      }
      return true;
    });
    if (!matches[0]) {
      throw new IllegalStateException("Refusing to start: the audit events imported into the shared database so far (up to seq " + after
          + ") are not the ones in " + files.dir() + ", whose import was interrupted. Restore the files the import started from, or"
          + " empty dsp_audit_event and remove the " + IMPORT_MARKER + " row of dsp_document to import these again.");
    }
    tx.executeWithoutResult(status -> {
      cluster.lockForTransaction(LOCK);
      insertRows(chunk);
      jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?) ON CONFLICT (name) DO UPDATE SET content = EXCLUDED.content,"
          + " version = dsp_document.version + 1, updated_at = now()", IMPORT_MARKER, localHead);
      PrunedThrough pruned = files.prunedThrough();
      if (pruned != null) recordPrunedThrough(pruned);
    });
    copied[0] += chunk.size();
    importCopied = copied[0];
    importUnderWay = false;
    if (copied[0] > 0) log.info("Imported {} audit events (up to seq {}) from {} into the shared database", copied[0], files.headSeq(), files.dir());
    return copied[0];
  }

  /**
   * What {@link #importFrom} has to do, under the append lock; with {@code begin}, a copy to start
   * is recorded as under way (before any event is copied, so no replica appends meanwhile).
   */
  private ImportPlan plan(FileAuditStore files, boolean begin) {
    if (files.headSeq() == 0) return ImportPlan.NONE;
    String localHead = files.headSeq() + ":" + files.headHash();
    String marker = importMarker();
    if (localHead.equals(marker)) return ImportPlan.NONE;
    if ((IMPORTING + localHead).equals(marker)) return ImportPlan.RESUME;
    // Whether the table holds anything: not a count of millions of rows at every start.
    boolean empty = jdbc.queryForList("SELECT 1 FROM dsp_audit_event LIMIT 1", Integer.class).isEmpty();
    if (!empty || (marker != null && marker.startsWith(IMPORTING))) {
      String why = !empty
          ? "already holds events, but the " + files.headSeq() + " audit events in " + files.dir() + " were "
              + (marker == null ? "never imported" : "not the ones imported")
          : "is importing the audit events of another instance";
      throw new IllegalStateException("Refusing to start: the shared database's audit store " + why
          + ". Upgrade a single instance to the database first, with its data volume, so it imports them; or, if these files"
          + " are an outdated copy, move them out of " + files.dir() + " (keep them as an archive) and start again.");
    }
    if (begin) {
      jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?) ON CONFLICT (name) DO UPDATE SET content = EXCLUDED.content,"
          + " version = dsp_document.version + 1, updated_at = now()", IMPORT_MARKER, IMPORTING + localHead);
    }
    return ImportPlan.START;
  }

  private String importMarker() {
    List<String> rows = jdbc.queryForList("SELECT content FROM dsp_document WHERE name = ?", String.class, IMPORT_MARKER);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private void insertChunk(List<Object[]> rows) {
    tx.executeWithoutResult(status -> {
      cluster.lockForTransaction(LOCK);
      insertRows(rows);
    });
  }

  private void insertRows(List<Object[]> rows) {
    for (int from = 0; from < rows.size(); from += PAGE) {
      jdbc.batchUpdate(INSERT, rows.subList(from, Math.min(rows.size(), from + PAGE)));
    }
  }

  /** "copied of total" while this replica copies its files in; null otherwise. */
  String importProgress() {
    return importTotal == 0 || !importUnderWay ? null : importCopied + " of " + importTotal;
  }

  /** Whether a copy of audit files into the database (by any replica) was under way when last checked. */
  boolean importUnderWay() {
    return importUnderWay;
  }

  /**
   * Refuses an append while a copy is under way (its events would fork the chain); once the table
   * holds events and no copy is under way, never checked again.
   */
  private void refuseWhileImporting(boolean hasEvents) {
    String marker = importMarker();
    boolean underWay = marker != null && marker.startsWith(IMPORTING);
    importUnderWay = underWay;
    if (underWay) {
      throw new IllegalStateException("The audit trail is being imported into the shared database; events can be stored once that"
          + " is done");
    }
    if (hasEvents) importSettled = true;
  }

  @Override
  public Path dir() {
    return dir;
  }

  @Override
  public long headSeq() {
    Long head = jdbc.queryForObject("SELECT coalesce(max(seq), 0) FROM dsp_audit_event", Long.class);
    return head == null ? 0 : head;
  }

  @Override
  public String headHash() {
    Stored head = head();
    return head == null ? AuditJson.GENESIS : AuditJson.hashOf(head.line());
  }

  private Stored head() {
    List<Stored> rows = jdbc.query("SELECT seq, line FROM dsp_audit_event ORDER BY seq DESC LIMIT 1", ROW);
    return rows.isEmpty() ? null : rows.get(0);
  }

  @Override
  public Instant lastWriteFailure() {
    return lastWriteFailure;
  }

  @Override
  public boolean writable() {
    try {
      if (importSettled) {
        jdbc.queryForObject("SELECT 1", Integer.class);
        return true;
      }
      // Not while audit files are being imported: appends are refused meanwhile.
      String marker = importMarker();
      importUnderWay = marker != null && marker.startsWith(IMPORTING);
      return !importUnderWay;
    } catch (DataAccessException e) {
      return false;
    }
  }

  @Override
  public Stored append(AuditEvent event, Runnable alongside, Consumer<Stored> afterCommit) throws IOException {
    // Within a caller's transaction (which already holds a connection, and the lock once it took
    // it) the append joins it as before; waiting here for other appends could then deadlock.
    if (TransactionSynchronizationManager.isActualTransactionActive()) return appendNow(event, alongside, afterCommit);
    boolean turn;
    try {
      turn = appending.tryLock(QUEUE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while waiting to write the audit event", e);
    }
    if (!turn) throw new IOException("The audit store is busy: earlier events were still being written after " + QUEUE_TIMEOUT.toSeconds() + " s");
    try {
      return appendNow(event, alongside, afterCommit);
    } finally {
      appending.unlock();
    }
  }

  private Stored appendNow(AuditEvent event, Runnable alongside, Consumer<Stored> afterCommit) throws IOException {
    Stored stored;
    try {
      stored = tx.execute(status -> {
        // A replica that holds the lock and stopped answering fails this append in seconds, not
        // after the statement timeout.
        jdbc.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
        cluster.lockForTransaction(LOCK);
        Stored head = head();
        if (!importSettled) refuseWhileImporting(head != null);
        long seq = head == null ? 1 : head.seq() + 1;
        String prev = head == null ? AuditJson.GENESIS : AuditJson.hashOf(head.line());
        AuditEvent chained = event.chained(seq, prev);
        String body = AuditJson.body(chained);
        String line = AuditJson.line(body, AuditJson.hash(prev, body));
        jdbc.update("INSERT INTO dsp_audit_event (seq, event_month, line) VALUES (?, ?, ?)", seq, monthOf(event.time()), line);
        // What goes with the event (the webhook outbox rows of an entry change) commits with it.
        if (alongside != null) alongside.run();
        return new Stored(seq, line);
      });
    } catch (RuntimeException e) {
      lastWriteFailure = Instant.now();
      throw new IOException(e.getMessage(), e);
    }
    lastWriteFailure = null;
    if (afterCommit != null) {
      if (TransactionSynchronizationManager.isActualTransactionActive() && TransactionSynchronizationManager.isSynchronizationActive()) {
        // Joined a caller's transaction: the event is stored when that commits, and not if it rolls
        // back, so it goes to the outputs then (AUD-20), not before.
        Stored committed = stored;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            afterCommit.accept(committed);
          }
        });
      } else {
        // Still holding the append queue: the outputs get this replica's events in seq order.
        afterCommit.accept(stored);
      }
    }
    synchronized (appended) {
      appended.notifyAll();
    }
    return stored;
  }

  /** Waits for an event of this replica, or polls the head (other replicas' events) once a second. */
  @Override
  public void awaitAfter(long seq, long timeoutMillis) throws InterruptedException {
    if (timeoutMillis <= 0 || headSeq() > seq) return;
    synchronized (appended) {
      appended.wait(Math.min(timeoutMillis, 1_000));
    }
  }

  @Override
  public List<Stored> readAfter(long afterSeq, int limit) {
    return jdbc.query("SELECT seq, line FROM dsp_audit_event WHERE seq > ? ORDER BY seq LIMIT ?", ROW, afterSeq, limit);
  }

  @Override
  public void scanNewestFirst(Predicate<YearMonth> monthFilter, long beforeSeq, Visitor visitor) {
    long before = beforeSeq;
    // Rows come newest seq first and their months only go back as seq falls (apart from a few
    // events written around a month boundary by replicas whose clocks differ). So once a whole
    // page of rows in a row has failed the month filter, everything older fails it too: stop
    // there instead of reading the rest of the table (AUD-03).
    int skippedInARow = 0;
    while (true) {
      List<Object[]> rows = jdbc.query("SELECT seq, line, event_month FROM dsp_audit_event WHERE seq < ? ORDER BY seq DESC LIMIT ?",
          (rs, i) -> new Object[] {new Stored(rs.getLong(1), rs.getString(2)), rs.getString(3)}, before, PAGE);
      if (rows.isEmpty()) return;
      for (Object[] r : rows) {
        Stored s = (Stored) r[0];
        before = s.seq();
        if (monthFilter != null && !monthFilter.test(YearMonth.parse((String) r[1]))) {
          if (++skippedInARow >= PAGE) return;
          continue;
        }
        skippedInARow = 0;
        if (!visitor.visit(s)) return;
      }
    }
  }

  /** Rows per query when the chain is walked oldest first (smaller in tests). */
  int walkPage = PAGE;

  @Override
  public void scanOldestFirst(Visitor visitor) {
    long after = Long.MIN_VALUE;
    while (true) {
      List<Stored> rows = jdbc.query("SELECT seq, line FROM dsp_audit_event WHERE seq > ? ORDER BY seq LIMIT ?", ROW, after, walkPage);
      if (rows.isEmpty()) return;
      for (Stored row : rows) {
        after = row.seq();
        Stored s = parse(row.line());
        if (!visitor.visit(s != null && s.seq() == row.seq() ? s : new Stored(-1, row.line()))) return;
      }
    }
  }

  @Override
  public Stored first() {
    List<Stored> rows = jdbc.query("SELECT seq, line FROM dsp_audit_event ORDER BY seq LIMIT 1", ROW);
    return rows.isEmpty() ? null : rows.get(0);
  }

  @Override
  public Pruned prune(Predicate<Stored> prunable) throws IOException {
    try {
      long head = headSeq();
      // Only the first and last events to prune and how many: never the whole range in memory.
      PruneRange range = prunableRange(prunable, head, new boolean[1]);
      if (range == null) return new Pruned(0, null, null, null, null);
      long upTo = range.last().seq();
      PrunedThrough through = new PrunedThrough(upTo, AuditJson.hashOf(range.last().line()));
      // Recorded first, then deleted oldest first a chunk at a time, each in its own transaction:
      // one statement deleting millions of rows held its locks and write-ahead log until the end
      // and could outlast the job's lock (AUD-15). An interrupted prune leaves only events
      // retention chose to delete, which verification accepts (as the file store does).
      tx.executeWithoutResult(status -> recordPrunedThrough(through));
      for (long to = Math.min(upTo, range.first().seq() + PRUNE_CHUNK - 1); ; to = Math.min(upTo, to + PRUNE_CHUNK)) {
        long chunkEnd = to;
        tx.executeWithoutResult(status -> jdbc.update("DELETE FROM dsp_audit_event WHERE seq <= ? AND seq < ?", chunkEnd, head));
        if (to >= upTo) break;
      }
      return new Pruned(range.count(), range.first().seq(), upTo, range.first().time(), range.last().time());
    } catch (DataAccessException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  @Override
  public PrunedThrough prunedThrough() {
    List<String> rows = jdbc.queryForList("SELECT content FROM dsp_document WHERE name = ?", String.class, PRUNED_MARKER);
    return rows.isEmpty() ? null : PrunedThrough.parse(rows.get(0));
  }

  /** In the caller's transaction; only ever forward. */
  private void recordPrunedThrough(PrunedThrough pruned) {
    PrunedThrough before = prunedThrough();
    if (before != null && before.seq() >= pruned.seq()) return;
    jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?) ON CONFLICT (name) DO UPDATE SET content = EXCLUDED.content,"
        + " version = dsp_document.version + 1, updated_at = now()", PRUNED_MARKER, pruned.text());
  }

  /** The month an event is filed under (for month filters), from its time. */
  static String monthOf(String time) {
    YearMonth m;
    try {
      m = YearMonth.from(Instant.parse(time).atZone(ZoneOffset.UTC));
    } catch (RuntimeException e) {
      m = YearMonth.now(ZoneOffset.UTC);
    }
    return m.toString();
  }
}
