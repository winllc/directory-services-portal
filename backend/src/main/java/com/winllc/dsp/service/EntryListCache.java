package com.winllc.dsp.service;

import com.winllc.dsp.model.DirectoryDefinition;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * The entry list searches the portal sorted itself (a directory without server-side sort and
 * virtual list view, or one that refused them for a search), kept briefly as the sorted DNs, so
 * that paging through them reads only each page's entries instead of every match again (ENT-08).
 *
 * <p>Page 1 always searches (and refreshes what is kept), so opening or reloading a list shows the
 * directory as it is. Later pages use the kept order while it is younger than {@link #TTL} and
 * nothing was written to that directory through this instance meanwhile; the entries of a page are
 * always read afresh. A change made elsewhere (another instance, another tool) shows on page 1, and
 * in the order of later pages within {@link #TTL}.
 *
 * <p>Kept per user and query. At most {@link #MAX_DNS} DNs are held in all, the least recently used
 * order going first.
 *
 * <p>Also remembers, for {@link #TTL}, the searches whose base entry is known not to match (so a
 * directory's sorted window holds only entries of the list).
 */
@Component
public class EntryListCache {
  static final Duration TTL = Duration.ofSeconds(60);
  static final int MAX_DNS = 100_000;
  private static final int MAX_BASE_CHECKS = 1_000;

  /** {@code definition} is compared whole, so any change to it misses. */
  record Key(String user, DirectoryDefinition definition, String filter, String sort, String order) {}

  /** The DNs of every match in order, whether there were more matches than were read, and the directory's id. */
  record Sorted(List<String> dns, boolean truncated, long at, String directory) {}

  /** A definition's search, for the base entry check. */
  record Search(DirectoryDefinition definition, String filter) {}

  private final Map<Key, Sorted> kept = new LinkedHashMap<>(16, 0.75f, true);
  private final Map<Search, Long> baseOutside = new LinkedHashMap<>(16, 0.75f, true);
  private int held;
  private long hits;

  /** The kept order for {@code key}, or null when there is none or it is too old. */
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

  synchronized void put(Key key, List<String> dns, boolean truncated, String directory) {
    remove(key);
    if (dns.size() > MAX_DNS) return;
    Iterator<Map.Entry<Key, Sorted>> oldest = kept.entrySet().iterator();
    while (held + dns.size() > MAX_DNS && oldest.hasNext()) {
      held -= oldest.next().getValue().dns().size();
      oldest.remove();
    }
    kept.put(key, new Sorted(List.copyOf(dns), truncated, System.nanoTime(), directory));
    held += dns.size();
  }

  private void remove(Key key) {
    Sorted old = kept.remove(key);
    if (old != null) held -= old.dns().size();
  }

  /** Whether the search's base entry was found not to match it within {@link #TTL}. */
  synchronized boolean baseOutside(Search search) {
    Long at = baseOutside.get(search);
    if (at == null) return false;
    if (System.nanoTime() - at > TTL.toNanos()) {
      baseOutside.remove(search);
      return false;
    }
    return true;
  }

  synchronized void markBaseOutside(Search search) {
    if (baseOutside.size() >= MAX_BASE_CHECKS) {
      Iterator<Search> oldest = baseOutside.keySet().iterator();
      oldest.next();
      oldest.remove();
    }
    baseOutside.put(search, System.nanoTime());
  }

  /** A change through the portal: the lists of that directory are searched again. */
  @EventListener
  public synchronized void changed(EntryChanged change) {
    kept.entrySet().removeIf(e -> {
      boolean drop = change.directory() == null || change.directory().equals(e.getValue().directory());
      if (drop) held -= e.getValue().dns().size();
      return drop;
    });
    baseOutside.clear();
  }

  /** Forgets everything kept (for instance after the directory was reloaded behind the portal's back). */
  public synchronized void clear() {
    kept.clear();
    baseOutside.clear();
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
