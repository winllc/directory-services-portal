package com.winllc.dsp.store;

import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.DatabaseProperties;
import com.winllc.dsp.cluster.SharedDocuments;
import com.winllc.dsp.cluster.UnknownFields;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.config.DirectoryProperties;
import com.winllc.dsp.model.CustomSchema;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.PermissionGrant;
import com.winllc.dsp.util.DurableFiles;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.web.ApiException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Persists portal configuration as a single JSON document. Updates are serialized, applied to a
 * deep copy (so a failing mutation changes nothing) and only then made current.
 *
 * <p>Alone, the document is {@code <dataDir>/portal-config.json}, written atomically (temp file +
 * rename). With the shared database it is the {@value #DOCUMENT} row of {@code dsp_document}: an
 * update locks it, applies the change to the latest version (whichever replica wrote it) and writes
 * the next version; reads check at most every {@code DSP_CONFIG_REFRESH} whether another replica
 * has written a newer one. On the first start with the database, an existing
 * {@code portal-config.json} is imported (the file is left as it was).
 */
@Component
public class ConfigStore {
  private static final Logger log = LoggerFactory.getLogger(ConfigStore.class);
  static final String DOCUMENT = "portal-config";
  static final String IMPORT_MARKER = "import/portal-config";
  /** The error code of a change refused because a newer release stored the configuration. */
  public static final String NEWER_CODE = "configuration_newer";

  private final JsonMapper mapper;
  private final JavaType storeType;
  private final Path file;
  private final SharedDocuments shared;
  private final long refreshMillis;
  private volatile StoreData data;
  private volatile long version;
  private volatile long checkedAt;
  /** Counts the configurations this replica has used: one more each time it changes here or is read from another replica. */
  private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();
  /** Held by the one reader checking the shared database for a newer version. */
  private final java.util.concurrent.locks.ReentrantLock refreshing = new java.util.concurrent.locks.ReentrantLock();

  public ConfigStore(JsonMapper mapper, PortalProperties props, Cluster cluster, DatabaseProperties database) {
    this.mapper = mapper;
    this.storeType = mapper.constructType(StoreData.class);
    this.file = Path.of(props.getDataDir()).toAbsolutePath().resolve("portal-config.json");
    this.shared = cluster.shared() ? cluster.documents() : null;
    Duration refresh = database.getConfigRefresh();
    this.refreshMillis = refresh == null ? 0 : Math.max(0, refresh.toMillis());
    if (shared == null) {
      this.data = loadFile();
      if (Files.exists(file)) persistMigration(loadedVersion);
    } else {
      StoreData local = loadFile();
      boolean hasLocal = hasContent(local);
      SharedDocuments.Doc doc = shared.get(DOCUMENT);
      if (!doc.exists()) {
        // Created from this instance's file when it has one (the first start of an upgraded
        // single instance), else empty; the marker records that the file was imported.
        String json = mapper.writeValueAsString(local);
        // The document and the marker that records the import are created together (CLU-07).
        doc = hasLocal ? shared.createIfAbsent(DOCUMENT, json, IMPORT_MARKER, contentHash(local)) : shared.createIfAbsent(DOCUMENT, json);
        if (hasLocal && doc.version() == 1 && doc.content().equals(json)) {
          log.info("Imported the portal configuration from {} into the shared database", file);
        }
      }
      SharedDocuments.Doc marker = shared.get(IMPORT_MARKER);
      if (hasLocal && !marker.exists() && doc.version() == 1 && doc.content().equals(mapper.writeValueAsString(local))) {
        // An import by an earlier version that stopped between the document and its marker: the
        // document is still this file's content, unchanged since, so the import is completed.
        marker = shared.createIfAbsent(IMPORT_MARKER, contentHash(local));
        log.warn("Completed the import of {} into the shared database (it was interrupted before it was recorded)", file);
      }
      if (hasLocal && marker.exists() && !marker.content().equals(contentHash(local)) && !marker.content().equals(legacyHash(local))) {
        // The database copy wins; say so, so an operator can tell this file is not in use.
        log.warn("{} differs from the configuration imported into the shared database; this file is not used (the shared"
            + " configuration is). Move it away once you have checked nothing in it is missing.", file);
      }
      if (hasLocal && !marker.exists()) {
        throw new IllegalStateException("Refusing to start: the shared database's configuration was created without importing "
            + file + ", which holds this instance's forms, definitions and grants. Upgrade a single instance to the database"
            + " first, with its data volume, so it imports them; or, if the database's configuration is the one to keep, move "
            + file + " away and start again.");
      }
      this.data = parse(doc.content());
      this.version = doc.version();
      this.checkedAt = System.currentTimeMillis();
      persistMigration(loadedVersion);
    }
  }

  /** The version of the configuration as last read, before {@link #normalize} upgraded it. */
  private int loadedVersion = StoreData.CURRENT_VERSION;

  /** The previous configuration, kept by each save: what is used when the file can't be read (ENT-12). */
  private Path backup() {
    return file.resolveSibling(file.getFileName() + ".bak");
  }

  private StoreData loadFile() {
    if (!Files.exists(file)) return new StoreData();
    try {
      StoreData loaded = read(file);
      log.info("Loaded portal configuration from {}", file);
      return loaded;
    } catch (RuntimeException e) {
      Path bak = backup();
      if (!Files.exists(bak)) throw new IllegalStateException("Could not read " + file + ": " + e.getMessage(), e);
      StoreData restored;
      try {
        restored = read(bak);
      } catch (RuntimeException alsoBad) {
        throw new IllegalStateException("Could not read " + file + " (" + e.getMessage() + ") nor its backup " + bak + " ("
            + alsoBad.getMessage() + ")", e);
      }
      // A crash while it was written (or a damaged disk) left it unreadable: start from the last
      // configuration saved before it, and keep the unreadable file for a look.
      Path aside = file.resolveSibling(file.getFileName() + ".unreadable");
      log.warn("Could not read {} ({}); using the previous configuration from {}. The unreadable file is kept as {}; the last change"
          + " before it may be missing.", file, LogSafe.of(e.getMessage()), bak, aside);
      try {
        Files.move(file, aside, StandardCopyOption.REPLACE_EXISTING);
        DurableFiles.write(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(restored));
      } catch (IOException | RuntimeException notRestored) {
        log.warn("Could not put the previous configuration back into {}: {}", file, LogSafe.of(notRestored.getMessage()));
      }
      return restored;
    }
  }

  private StoreData read(Path from) {
    if (Files.isRegularFile(from) && from.toFile().length() == 0) throw new IllegalStateException("the file is empty");
    StoreData raw = mapper.readValue(from.toFile(), StoreData.class);
    if (raw == null) throw new IllegalStateException("the file holds no configuration");
    loadedVersion = raw.version;
    return normalize(raw);
  }

  /** SHA-256 of a configuration as JSON: the import marker, to tell another instance's file from it. */
  private String contentHash(StoreData d) {
    return com.winllc.dsp.audit.AuditJson.sha256Hex(mapper.writeValueAsString(d));
  }

  /** {@link #contentHash} of the configuration as version 1 wrote it (no directories), as imported by an earlier version. */
  private String legacyHash(StoreData d) {
    StoreData v1 = mapper.convertValue(d, StoreData.class);
    v1.version = 1;
    v1.schemaCaches = null;
    v1.definitions.replaceAll(x -> x.withDirectory(null));
    v1.grants.replaceAll(x -> x.withDirectory(null));
    return contentHash(v1);
  }

  /** Whether a configuration holds anything an administrator made (worth importing). */
  static boolean hasContent(StoreData d) {
    return !d.forms.isEmpty() || !d.definitions.isEmpty() || !d.grants.isEmpty() || !d.dashboards.isEmpty() || !d.analyses.isEmpty();
  }

  private StoreData parse(String json) {
    StoreData raw = mapper.readValue(json, StoreData.class);
    loadedVersion = raw.version;
    return normalize(raw);
  }

  private static StoreData normalize(StoreData loaded) {
    if (loaded.customSchema == null) loaded.customSchema = CustomSchema.empty();
    // Files written before dashboards and analyses existed.
    if (loaded.dashboards == null) loaded.dashboards = new java.util.ArrayList<>();
    if (loaded.analyses == null) loaded.analyses = new java.util.ArrayList<>();
    if (loaded.schemaCaches == null) loaded.schemaCaches = new java.util.LinkedHashMap<>();
    migrateDirectories(loaded);
    return loaded;
  }

  /**
   * Version 2 (several LDAP directories): every definition belongs to a directory, and every grant
   * names the directory of its subject. What was stored before has neither, and belongs to the one
   * directory there was: {@value DirectoryProperties#DEFAULT_ID}, which also stands for the primary
   * directory when no directory has that id. Returns whether anything changed.
   */
  static boolean migrateDirectories(StoreData d) {
    boolean changed = d.version < StoreData.CURRENT_VERSION;
    if (d.definitions != null) {
      for (int i = 0; i < d.definitions.size(); i++) {
        DirectoryDefinition def = d.definitions.get(i);
        if (def.directory() == null || def.directory().isBlank()) {
          d.definitions.set(i, def.withDirectory(DirectoryProperties.DEFAULT_ID));
          changed = true;
        }
      }
    }
    if (d.grants != null) {
      for (int i = 0; i < d.grants.size(); i++) {
        PermissionGrant g = d.grants.get(i);
        if (g.directory() == null || g.directory().isBlank()) {
          String owner = d.definitions == null ? null : d.definitions.stream().filter(x -> x.id().equals(g.definitionId()))
              .map(DirectoryDefinition::directory).findFirst().orElse(null);
          d.grants.set(i, g.withDirectory(owner != null ? owner : DirectoryProperties.DEFAULT_ID));
          changed = true;
        }
      }
    }
    d.version = Math.max(d.version, StoreData.CURRENT_VERSION);
    return changed;
  }

  /** Writes a configuration of an earlier version back in the current one (once, at startup). */
  private void persistMigration(int loadedVersion) {
    if (loadedVersion >= StoreData.CURRENT_VERSION) return;
    try {
      update(d -> null);
    } catch (RuntimeException e) {
      // In use as upgraded either way; written with the next change.
      log.warn("Could not write the upgraded portal configuration back ({}); it is used as upgraded and written with the next change",
          e.getMessage());
      return;
    }
    log.info("Portal configuration upgraded to version {}: definitions and grants without a directory now belong to \"{}\"",
        StoreData.CURRENT_VERSION, DirectoryProperties.DEFAULT_ID);
  }

  /**
   * Current configuration. Treat as read-only; use {@link #update} to change it. Never waits for a
   * check of the shared database another request is making, nor for a change being written: it
   * returns the configuration in hand meanwhile (CLU-01).
   */
  public StoreData snapshot() {
    if (shared != null && System.currentTimeMillis() - checkedAt >= refreshMillis && refreshing.tryLock()) {
      try {
        refresh();
      } finally {
        refreshing.unlock();
      }
    }
    return data;
  }

  /**
   * Changes each time the configuration does: here, or on another replica (seen within {@code
   * DSP_CONFIG_REFRESH}). For keys of results computed from it, so that none outlives the
   * configuration it was computed with (MET-17). Read it before the configuration it describes.
   */
  public long generation() {
    return generation.get();
  }

  /** Reads the shared document again when another replica wrote a newer version. */
  private void refresh() {
    if (System.currentTimeMillis() - checkedAt < refreshMillis) return;
    try {
      long known = version;
      long current = shared.version(DOCUMENT);
      if (current != known) {
        SharedDocuments.Doc doc = shared.get(DOCUMENT);
        if (doc.exists()) {
          StoreData parsed = parse(doc.content());
          synchronized (this) {
            // A change written here meanwhile is newer: kept. A lower version than the one known
            // means the document was removed and written again: the database's copy it is.
            if (doc.version() > version || (current < known && version == known)) {
              data = parsed;
              generation.incrementAndGet();
              version = doc.version();
              log.debug("Configuration version {} loaded (changed on another replica)", version);
            }
          }
        }
      }
    } catch (RuntimeException e) {
      log.warn("Could not check the shared configuration for changes ({}); using version {}", e.getMessage(), version);
    }
    checkedAt = System.currentTimeMillis();
  }

  /**
   * Changes the configuration. With the shared database, the fields of the stored configuration
   * this release doesn't read (a newer release's, during a rolling upgrade) are kept (CLU-02).
   *
   * @throws ApiException 409 when the configuration was stored by a newer release in a format this
   *     one doesn't know ({@link StoreData#version} above {@link StoreData#CURRENT_VERSION}): it would
   *     be stored in the old format under the new number, and not upgraded again
   */
  public synchronized <T> T update(Function<StoreData, T> mutator) {
    return change(mutator, true);
  }

  /**
   * Stores what was read from a directory into an empty slot of the configuration (a schema read
   * for the first time), as {@link #update} does, without counting it as a change in {@link
   * #generation}: results computed before it were computed from the same data, read then, so they
   * stay valid. Another replica can't tell this from a change, and counts it once when it reads it.
   */
  public synchronized <T> T fill(Function<StoreData, T> mutator) {
    return change(mutator, false);
  }

  private <T> T change(Function<StoreData, T> mutator, boolean counted) {
    if (shared == null) {
      refuseNewer(data.version);
      StoreData draft = mapper.convertValue(data, StoreData.class);
      T result = mutator.apply(draft);
      persist(draft);
      data = draft;
      if (counted) generation.incrementAndGet();
      return result;
    }
    Object[] out = new Object[2];
    SharedDocuments.Doc written = shared.update(DOCUMENT, current -> {
      StoreData draft;
      if (current == null) {
        draft = new StoreData();
      } else {
        StoreData raw = mapper.readValue(current, StoreData.class);
        refuseNewer(raw.version);
        draft = normalize(raw);
      }
      out[0] = mutator.apply(draft);
      out[1] = draft;
      return UnknownFields.keep(mapper, storeType, current, mapper.writeValueAsString(draft));
    });
    data = (StoreData) out[1];
    if (counted) generation.incrementAndGet();
    version = written.version();
    checkedAt = System.currentTimeMillis();
    @SuppressWarnings("unchecked")
    T result = (T) out[0];
    return result;
  }

  /** A configuration stored in a newer format than this release's is not written over (see {@link #update}). */
  private static void refuseNewer(int storedVersion) {
    if (storedVersion <= StoreData.CURRENT_VERSION) return;
    throw new ApiException(HttpStatus.CONFLICT, "The portal configuration was last saved by a newer release of the portal (format "
        + storedVersion + "; this server knows up to " + StoreData.CURRENT_VERSION + "), so this server can't change it without"
        + " losing what the newer release added. Make the change on a server running the newer release, or once the upgrade has"
        + " finished.", NEWER_CODE);
  }

  /**
   * Stores a configuration: the one it replaces is kept as {@code portal-config.json.bak} first,
   * and both are written so that a crash leaves a whole file (ENT-12).
   */
  private void persist(StoreData draft) {
    try {
      StoreData previous = data;
      if (previous != null && Files.exists(file)) {
        DurableFiles.write(backup(), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(previous));
      }
      DurableFiles.write(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(draft));
    } catch (IOException e) {
      throw new UncheckedIOException("Could not write " + file, e);
    }
  }
}
