package com.winllc.dsp.cluster;

import com.winllc.dsp.util.DurableFiles;
import com.winllc.dsp.util.LogSafe;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * A small list of records kept as one JSON document: alone, a file in the data directory (written
 * atomically, readable by the portal's user only); with the shared database, the named
 * {@code dsp_document}. A file written before the database was configured is imported into it once.
 * For settings-sized data (API tokens, webhooks, access requests).
 *
 * <p>Reads take the copy in memory without waiting: with the shared database, one reader at a time
 * checks whether another replica changed the document, at most every {@code DSP_CONFIG_REFRESH}
 * (as the configuration does), while the others go on with the copy they have (CLU-01). Before,
 * every read (every API token check) waited in turn on one lock for a query to the database. A
 * change on this replica is seen by its next read at once.
 *
 * <p>A change keeps the fields of the stored items that this release doesn't read, as a newer
 * release writes them during a rolling upgrade (CLU-02): see {@link UnknownFields}. Items are
 * matched by their {@code id}, or by the key fields given.
 */
public final class SharedJsonList<T> {
  private static final Logger log = LoggerFactory.getLogger(SharedJsonList.class);

  /** The items as last read or written, the document's version, and when it was last checked. */
  private record Snapshot<T>(List<T> items, long version, long checkedAt) {}

  private final String document;
  private final Path file;
  private final JsonMapper mapper;
  private final TypeReference<List<T>> type;
  private final JavaType javaType;
  private final List<List<String>> keys;
  private final SharedDocuments shared;
  private final long refreshMillis;
  private final AtomicReference<Snapshot<T>> snapshot = new AtomicReference<>(new Snapshot<>(List.of(), 0, 0));
  private final ReentrantLock checking = new ReentrantLock();
  /**
   * When the copy was last read from the database or found to be its current version there
   * (P2-CLU-03). A check that fails leaves it as it was: the copy is used on, but is no longer
   * known to be what the database holds. On the steady clock (the wall clock can be set back),
   * and the moment the read or check began: what it found may have changed since.
   */
  private final java.util.concurrent.atomic.AtomicLong confirmedNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
  private volatile boolean lastCheckFailed;

  public SharedJsonList(String document, Path file, JsonMapper mapper, Cluster cluster, TypeReference<List<T>> type) {
    this(document, file, mapper, cluster, type, UnknownFields.DEFAULT_KEYS);
  }

  /** @param keys how a stored item is matched with the changed one, to keep what this release doesn't read */
  public SharedJsonList(String document, Path file, JsonMapper mapper, Cluster cluster, TypeReference<List<T>> type,
      List<List<String>> keys) {
    this.document = document;
    this.file = file;
    this.mapper = mapper;
    this.type = type;
    this.javaType = mapper.getTypeFactory().constructType(type);
    this.keys = keys;
    this.shared = cluster.shared() ? cluster.documents() : null;
    this.refreshMillis = shared == null ? 0 : shared.refresh().toMillis();
    load();
  }

  private void load() {
    if (shared != null) {
      long began = System.nanoTime();
      SharedDocuments.Doc doc = shared.get(document);
      if (!doc.exists() && Files.exists(file)) {
        try {
          doc = shared.createIfAbsent(document, mapper.writeValueAsString(parse(Files.readString(file, StandardCharsets.UTF_8))));
          log.info("Imported {} into the shared database", file);
        } catch (IOException | RuntimeException e) {
          log.error("Could not import {}: {}", file, LogSafe.of(e.getMessage()));
        }
      }
      use(doc);
      confirmed(began);
      return;
    }
    if (!Files.exists(file)) return;
    try {
      use(parse(Files.readString(file, StandardCharsets.UTF_8)), 0);
    } catch (IOException | RuntimeException e) {
      log.error("Could not read {}: {}; it is treated as empty until fixed", file, LogSafe.of(e.getMessage()));
    }
  }

  private List<T> parse(String json) {
    return new ArrayList<>(mapper.readValue(json, type));
  }

  private void use(SharedDocuments.Doc doc) {
    use(doc.exists() ? parse(doc.content()) : List.of(), doc.version());
  }

  /** Keeps these items unless a newer version is already kept (a slow check doesn't undo a change). */
  private void use(List<T> items, long version) {
    Snapshot<T> next = new Snapshot<>(List.copyOf(items), version, System.currentTimeMillis());
    snapshot.accumulateAndGet(next, (current, fresh) -> fresh.version() >= current.version() ? fresh : current);
  }

  /** With the shared database: reads the document again when another replica changed it. */
  private Snapshot<T> sync() {
    Snapshot<T> s = snapshot.get();
    if (System.currentTimeMillis() - s.checkedAt() < refreshMillis) return s;
    long began = System.nanoTime();
    try {
      long current = shared.version(document);
      if (current < s.version()) {
        // Removed and written again (versions start over): the database's copy it is, unless a
        // change was made here meanwhile (then the next check decides).
        SharedDocuments.Doc doc = shared.get(document);
        snapshot.compareAndSet(s, new Snapshot<>(doc.exists() ? List.copyOf(parse(doc.content())) : List.of(), doc.version(),
            System.currentTimeMillis()));
      } else if (current != s.version()) {
        use(shared.get(document));
      } else {
        snapshot.compareAndSet(s, new Snapshot<>(s.items(), s.version(), System.currentTimeMillis()));
      }
      confirmed(began);
    } catch (RuntimeException e) {
      // The copy in hand is used; checked again after the refresh interval, not on every read.
      // It is not confirmed: see unconfirmedTooLong.
      snapshot.compareAndSet(s, new Snapshot<>(s.items(), s.version(), System.currentTimeMillis()));
      lastCheckFailed = true;
      log.warn("Could not check the shared {} for changes: {}", document, LogSafe.of(e.getMessage()));
    }
    return snapshot.get();
  }

  /** The copy is what the database held at {@code began} (nanoTime) or later; a later confirmation is never replaced by an earlier one. */
  private void confirmed(long began) {
    confirmedNanos.accumulateAndGet(began, (kept, fresh) -> fresh - kept > 0 ? fresh : kept);
    lastCheckFailed = false;
  }

  /**
   * With the shared database: whether the copy has gone without a successful check against the
   * database for longer than {@link SharedDocuments#outageLimit} (P2-CLU-03). What is decided from
   * the list and can be undone on another replica (a token revoked there) must not be trusted then.
   * Never without the shared database, or with the limit at zero.
   */
  public boolean unconfirmedTooLong() {
    if (shared == null) return false;
    long limit = shared.outageLimit().toMillis();
    return limit > 0 && System.nanoTime() - confirmedNanos.get() > java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(limit);
  }

  /** Whether the latest check against the database failed (a write that can wait should). */
  public boolean lastCheckFailed() {
    return lastCheckFailed;
  }

  /** Where the list is kept, for messages: the file, or the shared database's document. */
  public String describe() {
    return shared != null ? "the shared database (dsp_document " + document + ")" : file.toString();
  }

  /** The current items (unmodifiable); never waits for another reader's check or a change. */
  public List<T> list() {
    Snapshot<T> s = snapshot.get();
    if (shared != null && System.currentTimeMillis() - s.checkedAt() >= refreshMillis && checking.tryLock()) {
      try {
        s = sync();
      } finally {
        checking.unlock();
      }
    }
    return s.items();
  }

  /** Applies a change to the latest items and stores them; on failure nothing changes. */
  public synchronized void change(Consumer<List<T>> change) throws IOException {
    if (shared != null) {
      long began = System.nanoTime();
      try {
        use(shared.update(document, current -> {
          List<T> list = current == null ? new ArrayList<>() : parse(current);
          change.accept(list);
          return UnknownFields.keep(mapper, javaType, keys, current, mapper.writeValueAsString(list));
        }));
        confirmed(began);
      } catch (RuntimeException e) {
        throw new IOException("Could not store " + document + ": " + e.getMessage(), e);
      }
      return;
    }
    Snapshot<T> s = snapshot.get();
    List<T> next = new ArrayList<>(s.items());
    change.accept(next);
    save(next);
    use(next, s.version() + 1);
  }

  private void save(List<T> list) throws IOException {
    DurableFiles.write(file, mapper.writeValueAsString(list).getBytes(StandardCharsets.UTF_8), DurableFiles.Option.OWNER_ONLY);
  }
}
