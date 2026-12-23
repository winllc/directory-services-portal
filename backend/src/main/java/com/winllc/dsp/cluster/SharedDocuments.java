package com.winllc.dsp.cluster;

import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Versioned JSON documents in {@code dsp_document}, shared by every replica: the portal
 * configuration, saved analysis results, audit API tokens and the audit forwarders' state. A change
 * reads the current version under a row lock and writes the next one, so concurrent changes from
 * different replicas are applied one after the other, never lost.
 */
public class SharedDocuments {
  /** A document's content and version (version 0: it doesn't exist). */
  public record Doc(String content, long version) {
    public boolean exists() {
      return version > 0;
    }
  }

  private static final Doc NONE = new Doc(null, 0);

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final Duration refresh;
  private volatile Duration outageLimit = Duration.ofMinutes(5);

  /** Documents whose readers check for another replica's change on every read. */
  public SharedDocuments(JdbcTemplate jdbc, TransactionTemplate tx) {
    this(jdbc, tx, Duration.ZERO);
  }

  /** {@code refresh}: how often readers of a kept copy check whether another replica changed it ({@code DSP_CONFIG_REFRESH}). */
  public SharedDocuments(JdbcTemplate jdbc, TransactionTemplate tx, Duration refresh) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.refresh = refresh == null || refresh.isNegative() ? Duration.ZERO : refresh;
  }

  /** How often a copy kept in memory is checked against the database. */
  public Duration refresh() {
    return refresh;
  }

  /**
   * How long a copy that could not be checked against the database is still trusted for accepting
   * a token ({@code DSP_TOKEN_OUTAGE_LIMIT}, P2-CLU-03); zero: without limit.
   */
  public Duration outageLimit() {
    return outageLimit;
  }

  public SharedDocuments outageLimit(Duration limit) {
    this.outageLimit = limit == null || limit.isNegative() ? Duration.ZERO : limit;
    return this;
  }

  public Doc get(String name) {
    List<Doc> rows = jdbc.query("SELECT content, version FROM dsp_document WHERE name = ?",
        (rs, i) -> new Doc(rs.getString(1), rs.getLong(2)), name);
    return rows.isEmpty() ? NONE : rows.get(0);
  }

  /** The current version, 0 when the document doesn't exist (a cheap check before re-reading). */
  /** The names of the documents starting with {@code prefix} (which holds no LIKE wildcard) not written for {@code olderThan}. */
  public List<String> names(String prefix, Duration olderThan) {
    return jdbc.queryForList("SELECT name FROM dsp_document WHERE name LIKE ? AND updated_at < now() - ? * interval '1 millisecond'",
        String.class, prefix + "%", olderThan.toMillis());
  }

  public long version(String name) {
    List<Long> rows = jdbc.query("SELECT version FROM dsp_document WHERE name = ?", (rs, i) -> rs.getLong(1), name);
    return rows.isEmpty() ? 0 : rows.get(0);
  }

  /**
   * Creates the document when it doesn't exist yet (another replica may have just created it: then
   * nothing changes). Returns the document as it now is.
   */
  public Doc createIfAbsent(String name, String content) {
    return tx.execute(status -> {
      // Under the lock update() creates a document under: without it this insert could land
      // between an update's read and its insert, which then failed on the duplicate (P2-CLU-09).
      Cluster.advisoryXactLock(jdbc, "dsp_document:" + name);
      jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?) ON CONFLICT (name) DO NOTHING", name, content);
      return get(name);
    });
  }

  /**
   * As above, and when this call creates the document it also creates {@code marker} with
   * {@code markerContent}, in the same transaction: a crash between the two can't leave the
   * document without its marker (CLU-07).
   */
  public Doc createIfAbsent(String name, String content, String marker, String markerContent) {
    return tx.execute(status -> {
      Cluster.advisoryXactLock(jdbc, "dsp_document:" + name);
      int created = jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?) ON CONFLICT (name) DO NOTHING", name, content);
      if (created == 1) {
        jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?) ON CONFLICT (name) DO NOTHING", marker, markerContent);
      }
      return get(name);
    });
  }

  /**
   * Changes a document: {@code change} gets the current content (null when there is none) under a
   * row lock and returns the new content (null deletes the document, the same content leaves it
   * unchanged). Returns the document as written. Exceptions from {@code change} roll back.
   */
  public Doc update(String name, UnaryOperator<String> change) {
    return tx.execute(status -> {
      // Locks the row, or (for a new document) serializes creators on its name.
      Cluster.advisoryXactLock(jdbc, "dsp_document:" + name);
      Doc current = get(name);
      String next = change.apply(current.content());
      if (next == null) {
        if (current.exists()) jdbc.update("DELETE FROM dsp_document WHERE name = ?", name);
        return NONE;
      }
      if (next.equals(current.content())) return current;
      if (current.exists()) {
        jdbc.update("UPDATE dsp_document SET content = ?, version = version + 1, updated_at = now() WHERE name = ?", next, name);
        return new Doc(next, current.version() + 1);
      }
      jdbc.update("INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?)", name, next);
      return new Doc(next, 1);
    });
  }

  /**
   * Replaces a document whatever its version (for values with one writer, e.g. a result), under
   * the same lock as {@link #update}. The current content isn't read: for a large result that was
   * a download of the old one with every save (ANA-05).
   */
  public void put(String name, String content) {
    tx.executeWithoutResult(status -> {
      Cluster.advisoryXactLock(jdbc, "dsp_document:" + name);
      jdbc.update("""
          INSERT INTO dsp_document (name, version, content) VALUES (?, 1, ?)
          ON CONFLICT (name) DO UPDATE SET content = EXCLUDED.content, version = dsp_document.version + 1, updated_at = now()""",
          name, content);
    });
  }

  /**
   * Deletes a document, under the same lock as {@link #update}: a change running at the same time
   * either comes before (and is deleted) or after, never writes the document back half way (CLU-06).
   */
  public void delete(String name) {
    update(name, current -> null);
  }
}
