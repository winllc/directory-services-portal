package com.winllc.dsp.service;

import com.winllc.dsp.model.DirectoryEntry;
import com.winllc.dsp.model.DirectoryDefinition;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * The sorted results of entry list searches, kept briefly so that paging through them does not
 * search the directory again (ENT-08: each page used to read up to 1000 entries to show 25).
 *
 * <p>Page 1 always searches (and refreshes what is kept), so opening or reloading a list shows the
 * directory as it is. Later pages use the kept result while it is younger than {@link #TTL} and
 * nothing was written to that directory through this instance meanwhile; a change made elsewhere
 * (another instance, another tool) shows on page 1, and on later pages within {@link #TTL}.
 *
 * <p>Kept per user and query. At most {@link #MAX_ENTRIES} entries are held in all, the least
 * recently used result going first.
 */
@Component
public class EntryListCache {
  static final Duration TTL = Duration.ofSeconds(60);
  static final int MAX_ENTRIES = 50_000;

  /** {@code definition} is compared whole, so any change to it misses. */
  record Key(String user, DirectoryDefinition definition, String filter, String sort, String order) {}

  record Sorted(List<DirectoryEntry> entries, boolean truncated, long at, String directory) {}

  private final Map<Key, Sorted> kept = new LinkedHashMap<>(16, 0.75f, true);
  private int held;
  private long hits;

  /** The kept result for {@code key}, or null when there is none or it is too old. */
  synchronized Sorted get(Key key) {
    Sorted s = kept.get(key);
    if (s == null) return null;
    if (System.nanoTime() - s.at() > TTL.toNanos()) {
      remove(key);
      return null;
    }
    hits++;
    return s;
  }

  synchronized void put(Key key, List<DirectoryEntry> entries, boolean truncated, String directory) {
    remove(key);
    if (entries.size() > MAX_ENTRIES) return;
    Iterator<Map.Entry<Key, Sorted>> oldest = kept.entrySet().iterator();
    while (held + entries.size() > MAX_ENTRIES && oldest.hasNext()) {
      held -= oldest.next().getValue().entries().size();
      oldest.remove();
    }
    kept.put(key, new Sorted(List.copyOf(entries), truncated, System.nanoTime(), directory));
    held += entries.size();
  }

  private void remove(Key key) {
    Sorted old = kept.remove(key);
    if (old != null) held -= old.entries().size();
  }

  /** A change through the portal: the lists of that directory are searched again. */
  @EventListener
  public synchronized void changed(EntryChanged change) {
    kept.entrySet().removeIf(e -> {
      boolean drop = change.directory() == null || change.directory().equals(e.getValue().directory());
      if (drop) held -= e.getValue().entries().size();
      return drop;
    });
  }

  /** Forgets every kept result (for instance after the directory was reloaded behind the portal's back). */
  public synchronized void clear() {
    kept.clear();
    held = 0;
  }

  synchronized int size() {
    return kept.size();
  }

  synchronized int held() {
    return held;
  }

  synchronized long hits() {
    return hits;
  }
}
