package com.winllc.dsp.analysis;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedDocuments;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.util.DurableFiles;
import com.winllc.dsp.util.LogSafe;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The latest result of each saved analysis, kept in {@code <dataDir>/analysis-results/<id>.json}
 * so it can be reopened later (and survives restarts) without running the analysis again. The
 * few most recently read results stay in memory, since their findings are browsed page by page.
 * With the shared database each result is the {@code analysis-result/<id>} document instead, so
 * every replica can show it; files from before are imported when first read.
 */
@Component
public class AnalysisResultStore {
  private static final Logger log = LoggerFactory.getLogger(AnalysisResultStore.class);
  private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

  /** A stored result and the version of the analysis settings it was computed with. */
  public record Stored(String analysisUpdatedAt, String ranBy, AnalysisResult result) {}

  private static final int CACHED = 4;

  private record Cached(Object modified, Stored stored) {}

  private final JsonMapper mapper;
  private final Path dir;
  private final Map<String, Cached> cache = new LinkedHashMap<>(8, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
      return size() > CACHED;
    }
  };

  private final SharedDocuments shared;

  public AnalysisResultStore(JsonMapper mapper, PortalProperties props, Cluster cluster) {
    this.mapper = mapper;
    this.dir = Path.of(props.getDataDir()).toAbsolutePath().resolve("analysis-results").normalize();
    this.shared = cluster.shared() ? cluster.documents() : null;
  }

  private static String document(String id) {
    if (id == null || !SAFE_ID.matcher(id).matches() || id.startsWith(".")) throw new IllegalArgumentException("Invalid analysis id");
    return "analysis-result/" + id;
  }

  /** The result file of an analysis: the id must be a plain name, and the file inside {@link #dir}. */
  private Path file(String id) {
    if (id == null || !SAFE_ID.matcher(id).matches() || id.startsWith(".")) throw new IllegalArgumentException("Invalid analysis id");
    Path f = dir.resolve(id + ".json").normalize();
    if (!f.startsWith(dir) || !f.getParent().equals(dir)) throw new IllegalArgumentException("Invalid analysis id");
    return f;
  }

  public void save(String id, Stored stored) {
    forget(id);
    if (shared != null) {
      file(id);
      shared.put(document(id), mapper.writeValueAsString(stored));
      return;
    }
    try {
      // A temporary file of its own: two saves of one analysis at once (a run finishing while it
      // is renamed) used to write the same temporary file and could move a mix of both (ANA-09).
      DurableFiles.write(file(id), out -> mapper.writeValue(out, stored), DurableFiles.Option.UNIQUE_TEMP);
    } catch (IOException e) {
      throw new UncheckedIOException("Could not store the analysis result", e);
    }
  }

  public Stored load(String id) {
    Path f = file(id);
    if (shared != null) return loadShared(id, f);
    try {
      if (!Files.exists(f)) {
        forget(id);
        return null;
      }
      FileTime modified = Files.getLastModifiedTime(f);
      synchronized (cache) {
        Cached c = cache.get(id);
        if (c != null && c.modified().equals(modified)) return c.stored();
      }
      Stored stored = mapper.readValue(f.toFile(), Stored.class);
      synchronized (cache) {
        cache.put(id, new Cached(modified, stored));
      }
      return stored;
    } catch (IOException e) {
      log.warn("Could not read analysis result {}: {}", LogSafe.of(f), LogSafe.of(e.getMessage()));
      return null;
    } catch (RuntimeException e) {
      log.warn("Ignoring unreadable analysis result {}: {}", LogSafe.of(f), LogSafe.of(e.getMessage()));
      return null;
    }
  }

  public void delete(String id) {
    forget(id);
    if (shared != null) shared.delete(document(id));
    try {
      Files.deleteIfExists(file(id));
    } catch (IOException e) {
      log.warn("Could not delete the stored result of analysis {}: {}", LogSafe.of(id), LogSafe.of(e.getMessage()));
    }
  }

  private Stored loadShared(String id, Path f) {
    try {
      // The copy kept here, while it is the current version: the version alone is asked for. Each
      // page of findings, and each poll, downloaded the whole result before (ANA-05).
      Cached kept;
      synchronized (cache) {
        kept = cache.get(id);
      }
      if (kept != null && kept.modified().equals(shared.version(document(id)))) return kept.stored();
      SharedDocuments.Doc doc = shared.get(document(id));
      if (!doc.exists() && Files.exists(f)) {
        // A result saved before the shared database: imported on first read.
        doc = shared.createIfAbsent(document(id), Files.readString(f));
      }
      if (!doc.exists()) {
        forget(id);
        return null;
      }
      synchronized (cache) {
        Cached c = cache.get(id);
        if (c != null && c.modified().equals(doc.version())) return c.stored();
      }
      Stored stored = mapper.readValue(doc.content(), Stored.class);
      synchronized (cache) {
        cache.put(id, new Cached(doc.version(), stored));
      }
      return stored;
    } catch (IOException | RuntimeException e) {
      log.warn("Could not read analysis result {}: {}", LogSafe.of(id), LogSafe.of(e.getMessage()));
      return null;
    }
  }

  private void forget(String id) {
    synchronized (cache) {
      cache.remove(id);
    }
  }

  /** Results written within this time are left alone by {@link #removeOrphans}: their analysis may have been created a moment ago on another replica. */
  static final java.time.Duration ORPHAN_AGE = java.time.Duration.ofHours(1);

  /**
   * Removes the stored results whose analysis no longer exists (P2-JOB-07, P2-CLU-07: results
   * stored after their analysis was deleted stayed for good, and nothing listed them). The stored
   * results are listed first and the analyses that exist asked for after, so a result is never
   * taken for an orphan because its analysis is newer than the list of them. Returns how many were removed.
   */
  public int removeOrphans(java.util.function.Supplier<java.util.Set<String>> existing) {
    return removeOrphans(existing, ORPHAN_AGE);
  }

  int removeOrphans(java.util.function.Supplier<java.util.Set<String>> existing, java.time.Duration age) {
    java.util.Set<String> stored = new java.util.LinkedHashSet<>();
    if (shared != null) {
      for (String name : shared.names("analysis-result/", age)) stored.add(name.substring("analysis-result/".length()));
    }
    if (Files.isDirectory(dir)) {
      long before = System.currentTimeMillis() - age.toMillis();
      try (java.util.stream.Stream<Path> files = Files.list(dir)) {
        for (Path f : (Iterable<Path>) files::iterator) {
          String name = f.getFileName().toString();
          if (!name.endsWith(".json") || !Files.isRegularFile(f) || Files.getLastModifiedTime(f).toMillis() >= before) continue;
          stored.add(name.substring(0, name.length() - ".json".length()));
        }
      } catch (IOException e) {
        log.warn("Could not list the stored analysis results: {}", LogSafe.of(e.getMessage()));
      }
    }
    stored.removeIf(id -> !SAFE_ID.matcher(id).matches() || id.startsWith("."));
    if (stored.isEmpty()) return 0;
    java.util.Set<String> kept = existing.get();
    int removed = 0;
    for (String id : stored) {
      if (kept.contains(id)) continue;
      delete(id);
      removed++;
    }
    return removed;
  }
}
