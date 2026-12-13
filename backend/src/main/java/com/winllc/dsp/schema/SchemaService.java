package com.winllc.dsp.schema;

import com.winllc.dsp.ldap.Directories;
import com.winllc.dsp.ldap.SchemaMapper;
import com.winllc.dsp.model.AttributeTypeDef;
import com.winllc.dsp.model.CustomSchema;
import com.winllc.dsp.model.ObjectClassDef;
import com.winllc.dsp.model.SchemaSnapshot;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.store.StoreData;
import com.winllc.dsp.web.ApiException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Pulls each directory's schema, keeps portal-side custom definitions (shared by every directory)
 * and merges the two (custom definitions override server ones with the same OID or name). Methods
 * without a directory work on the primary one.
 */
@Service
public class SchemaService {
  private static final Logger log = LoggerFactory.getLogger(SchemaService.class);

  private final Directories directories;
  private final ConfigStore store;
  private final Map<String, Cached> cached = new ConcurrentHashMap<>();
  /**
   * After a failed read, a directory's schema isn't read again for this long, except when an
   * administrator asks for it ({@link #refresh(String)}): before, every request that needed the
   * schema tried again, each waiting for the directory to time out (ENT-13).
   */
  static final java.time.Duration RETRY_AFTER = java.time.Duration.ofSeconds(60);
  /** When each directory's schema last failed to be read ({@link #clock}); gone once it is read. */
  private final Map<String, Long> failedAt = new ConcurrentHashMap<>();
  /** One read of a directory's schema at a time: callers that need it meanwhile wait for that one. */
  private final Map<String, Object> reading = new ConcurrentHashMap<>();
  java.util.function.LongSupplier clock = System::nanoTime;

  private record Cached(StoreData stamp, SchemaIndex index) {}

  public SchemaService(Directories directories, ConfigStore store) {
    this.directories = directories;
    this.store = store;
  }

  /** Read the primary directory's schema from the server and cache it. */
  public SchemaSnapshot refresh() {
    return refresh(null);
  }

  /** Read a directory's schema from its server and cache it (the primary one's in {@code schemaCache}). */
  public SchemaSnapshot refresh(String directoryId) {
    return read(directoryId, true);
  }

  /**
   * Reads a directory's schema and caches it. A first read ({@code replacing} false, the cache being
   * empty) is not a configuration change: everything computed so far read the schema the same way,
   * so results cached from it stay valid (MET-17). Reading it again on request replaces what may
   * have been different: that is a change.
   */
  private SchemaSnapshot read(String directoryId, boolean replacing) {
    Directories.Directory dir = directories.require(directoryId);
    SchemaSnapshot schema = dir.ldap().readSchema();
    failedAt.remove(dir.id());
    Function<StoreData, Object> put = d -> {
      if (dir.primary()) {
        d.schemaCache = schema;
      } else {
        if (d.schemaCaches == null) d.schemaCaches = new java.util.LinkedHashMap<>();
        d.schemaCaches.put(dir.id(), schema);
      }
      return null;
    };
    if (replacing) {
      store.update(put);
    } else {
      store.fill(put);
    }
    return schema;
  }

  private static SchemaSnapshot cachedSchema(StoreData d, Directories.Directory dir) {
    if (dir.primary()) return d.schemaCache;
    return d.schemaCaches == null ? null : d.schemaCaches.get(dir.id());
  }

  public SchemaSnapshot serverSchema() {
    return serverSchema(null);
  }

  public SchemaSnapshot serverSchema(String directoryId) {
    Directories.Directory dir = directories.find(directoryId).orElse(directories.primary());
    if (cachedSchema(store.snapshot(), dir) == null && directories.enabled(dir) && !failedRecently(dir.id())) {
      synchronized (reading.computeIfAbsent(dir.id(), k -> new Object())) {
        // Read meanwhile by the caller this one waited for, or failed just now.
        if (cachedSchema(store.snapshot(), dir) == null && !failedRecently(dir.id())) {
          try {
            read(dir.id(), false);
          } catch (RuntimeException e) {
            failedAt.put(dir.id(), clock.getAsLong());
            log.warn("Could not read the schema from directory {} (not tried again for {} s): {}", dir.id(), RETRY_AFTER.toSeconds(),
                e.getMessage());
          }
        }
      }
    }
    return cachedSchema(store.snapshot(), dir);
  }

  private boolean failedRecently(String directoryId) {
    Long at = failedAt.get(directoryId);
    return at != null && clock.getAsLong() - at < RETRY_AFTER.toNanos();
  }

  /** The primary directory's merged (server + custom) schema index. */
  public SchemaIndex mergedIndex() {
    return mergedIndex(null);
  }

  /** A directory's merged (server + custom) schema index; rebuilt only when the store changes. */
  public SchemaIndex mergedIndex(String directoryId) {
    Directories.Directory dir = directories.find(directoryId).orElse(directories.primary());
    serverSchema(dir.id());
    StoreData snap = store.snapshot();
    Cached c = cached.get(dir.id());
    if (c == null || c.stamp() != snap) {
      c = new Cached(snap, new SchemaIndex(merge(cachedSchema(snap, dir), snap.customSchema)));
      cached.put(dir.id(), c);
    }
    return c.index();
  }

  public CustomSchema custom() {
    return store.snapshot().customSchema;
  }

  static SchemaSnapshot merge(SchemaSnapshot server, CustomSchema custom) {
    List<AttributeTypeDef> attrs = mergeList(
        server == null ? List.of() : server.attributeTypes(), custom.attributeTypes(), a -> keys(a.oid(), a.names()));
    List<ObjectClassDef> classes = mergeList(
        server == null ? List.of() : server.objectClasses(), custom.objectClasses(), o -> keys(o.oid(), o.names()));
    return new SchemaSnapshot(attrs, classes, server == null ? null : server.fetchedAt(), server == null ? null : server.subschemaDn());
  }

  private static Set<String> keys(String oid, List<String> names) {
    Set<String> k = new HashSet<>();
    k.add(oid.toLowerCase(Locale.ROOT));
    names.forEach(n -> k.add(n.toLowerCase(Locale.ROOT)));
    return k;
  }

  private static <T> List<T> mergeList(List<T> base, List<T> over, Function<T, Set<String>> keyFn) {
    Set<String> overKeys = new HashSet<>();
    over.forEach(o -> overKeys.addAll(keyFn.apply(o)));
    List<T> out = new ArrayList<>();
    for (T b : base) if (keyFn.apply(b).stream().noneMatch(overKeys::contains)) out.add(b);
    out.addAll(over);
    return out;
  }

  private static <T> void upsert(List<T> list, T item, Function<T, Set<String>> keyFn) {
    Set<String> k = keyFn.apply(item);
    for (int i = 0; i < list.size(); i++) {
      if (keyFn.apply(list.get(i)).stream().anyMatch(k::contains)) {
        list.set(i, item);
        return;
      }
    }
    list.add(item);
  }

  public AttributeTypeDef upsertAttributeType(AttributeTypeDef def, String originalOid) {
    AttributeTypeDef item = def.withSource("custom");
    return store.update(d -> {
      List<AttributeTypeDef> list = d.customSchema.attributeTypes();
      if (originalOid != null) list.removeIf(x -> x.oid().equals(originalOid));
      upsert(list, item, a -> keys(a.oid(), a.names()));
      return item;
    });
  }

  public ObjectClassDef upsertObjectClass(ObjectClassDef def, String originalOid) {
    ObjectClassDef item = def.withSource("custom");
    return store.update(d -> {
      List<ObjectClassDef> list = d.customSchema.objectClasses();
      if (originalOid != null) list.removeIf(x -> x.oid().equals(originalOid));
      upsert(list, item, o -> keys(o.oid(), o.names()));
      return item;
    });
  }

  public void deleteAttributeType(String oid) {
    store.update(d -> {
      if (!d.customSchema.attributeTypes().removeIf(x -> x.oid().equals(oid))) throw ApiException.notFound("Custom schema element not found");
      return null;
    });
  }

  public void deleteObjectClass(String oid) {
    store.update(d -> {
      if (!d.customSchema.objectClasses().removeIf(x -> x.oid().equals(oid))) throw ApiException.notFound("Custom schema element not found");
      return null;
    });
  }

  public record ImportResult(int attributeTypes, int objectClasses, List<String> errors) {}

  /** Import schema text (OpenLDAP .schema, LDIF or raw descriptions) as custom definitions. */
  public ImportResult importText(String text) {
    SchemaMapper.ParsedText parsed = SchemaMapper.parseText(text, "custom");
    if (parsed.attributeTypes().isEmpty() && parsed.objectClasses().isEmpty()) {
      throw ApiException.badRequest(parsed.errors().isEmpty() ? "No attribute types or object classes found in the text" : parsed.errors().get(0));
    }
    store.update(d -> {
      parsed.attributeTypes().forEach(a -> upsert(d.customSchema.attributeTypes(), a, x -> keys(x.oid(), x.names())));
      parsed.objectClasses().forEach(o -> upsert(d.customSchema.objectClasses(), o, x -> keys(x.oid(), x.names())));
      return null;
    });
    return new ImportResult(parsed.attributeTypes().size(), parsed.objectClasses().size(), parsed.errors());
  }

  /** Custom definitions in OpenLDAP .schema syntax. */
  public String exportCustom() {
    StringBuilder sb = new StringBuilder("# Custom schema exported from Directory Services Portal\n");
    custom().attributeTypes().forEach(a -> sb.append("attributetype ").append(SchemaMapper.format(a)).append('\n'));
    custom().objectClasses().forEach(o -> sb.append("objectclass ").append(SchemaMapper.format(o)).append('\n'));
    return sb.toString();
  }
}
