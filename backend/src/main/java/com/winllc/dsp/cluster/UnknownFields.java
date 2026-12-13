package com.winllc.dsp.cluster;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Keeps what a newer release stored and this one doesn't read (CLU-02).
 *
 * <p>The documents the replicas share are rewritten whole: read into this release's model,
 * changed, written back. During a rolling upgrade a replica still on the older release would drop,
 * with the first change made there, every field only the newer release knows (a new setting of a
 * form field, say), for all replicas. {@link #keep} puts them back into the document about to be
 * written: each field of the stored document that this release's model doesn't read is copied to
 * the same place in the new one, unless the change removed that place.
 *
 * <p>The place is found by name in objects and, in lists, by the element's key: its {@code id}
 * (else {@code oid}, else {@code name}), or the fields given. A list element the change removed
 * stays removed, and one whose key changed, or whose key is not unique, loses them. A field this
 * release reads, under any name, is never copied: a value the change cleared stays cleared, and a
 * field read under an older name ({@code @JsonAlias}) can't come back to override the new one.
 */
public final class UnknownFields {
  private static final Logger log = LoggerFactory.getLogger(UnknownFields.class);

  /** How list elements are matched when no key is given: the first of these the element has. */
  public static final List<List<String>> DEFAULT_KEYS = List.of(List.of("id"), List.of("oid"), List.of("name"));

  /** Beyond this many unknown fields, they are not checked one by one (see {@link #readByNoOne}). */
  private static final int MAX_SINGLE_CHECKS = 64;

  private UnknownFields() {}

  /** {@link #keep(JsonMapper, JavaType, List, String, String)} with {@link #DEFAULT_KEYS}. */
  public static String keep(JsonMapper mapper, JavaType type, String stored, String next) {
    return keep(mapper, type, DEFAULT_KEYS, stored, next);
  }

  /**
   * {@code next} (this release's document, about to replace {@code stored}) with the fields of
   * {@code stored} that {@code type} doesn't read put back; {@code stored} itself when the result
   * is the same document, so that a change that changed nothing writes nothing.
   *
   * @param keys how list elements are matched: the first key whose fields an element has
   */
  public static String keep(JsonMapper mapper, JavaType type, List<List<String>> keys, String stored, String next) {
    if (stored == null || next == null) return next;
    try {
      return merged(mapper, type, keys, stored, next);
    } catch (RuntimeException e) {
      // The change is written as before this was kept, rather than refused.
      log.warn("Could not keep the stored fields this release doesn't read: {}", e.toString());
      return next;
    }
  }

  private static String merged(JsonMapper mapper, JavaType type, List<List<String>> keys, String stored, String next) {
    JsonNode s = mapper.readTree(stored);
    if (s == null || !s.isContainer()) return next;
    JsonNode known = reading(mapper, type, stored);
    List<List<Object>> unknown = new ArrayList<>();
    collect(s, known, new ArrayList<>(), unknown);
    if (unknown.isEmpty()) return next;
    unknown = readByNoOne(mapper, type, s, known, unknown);
    if (unknown.isEmpty()) return next;
    JsonNode n = mapper.readTree(next);
    int kept = 0;
    for (List<Object> path : unknown) {
      if (copy(s, n, path, keys)) kept++;
    }
    if (kept == 0) return next;
    if (n.equals(s)) return stored;
    log.debug("Kept {} field(s) this release doesn't read, of {} stored", kept, unknown.size());
    return mapper.writeValueAsString(n);
  }

  /** The document as this release reads it, written back: what it would store. */
  private static JsonNode reading(JsonMapper mapper, JavaType type, String json) {
    return mapper.valueToTree(mapper.readValue(json, type));
  }

  /**
   * The paths (field names, and list positions in {@code s}) of the fields of {@code s} that are
   * not in {@code known}, its reading by this release. Nulls are left out: absent or null reads the
   * same.
   */
  private static void collect(JsonNode s, JsonNode known, List<Object> path, List<List<Object>> out) {
    if (known == null) return;
    if (s.isObject() && known.isObject()) {
      for (var e : s.properties()) {
        List<Object> at = append(path, e.getKey());
        JsonNode k = known.get(e.getKey());
        if (k != null) {
          collect(e.getValue(), k, at, out);
        } else if (!e.getValue().isNull()) {
          out.add(at);
        }
      }
    } else if (s.isArray() && known.isArray() && s.size() == known.size()) {
      // A list is read element by element, in order.
      for (int i = 0; i < s.size(); i++) collect(s.get(i), known.get(i), append(path, i), out);
    }
  }

  /**
   * Of the candidate fields, those the reading of the document doesn't depend on: a field this
   * release reads but doesn't write back as such (read under an older name, or turned into another
   * field) is not unknown, and copying it back could override the field it was turned into. Usually
   * one more reading settles it for all of them; else each is checked alone, up to a limit (past it,
   * none is kept: as before this check, rather than risk it).
   */
  private static List<List<Object>> readByNoOne(JsonMapper mapper, JavaType type, JsonNode s, JsonNode known,
      List<List<Object>> candidates) {
    if (sameReading(mapper, type, without(s, candidates), known)) return candidates;
    if (candidates.size() > MAX_SINGLE_CHECKS) {
      log.debug("{} stored fields this release doesn't write; too many to check one by one, not kept", candidates.size());
      return List.of();
    }
    List<List<Object>> out = new ArrayList<>();
    for (List<Object> c : candidates) {
      if (sameReading(mapper, type, without(s, List.of(c)), known)) out.add(c);
    }
    return out;
  }

  private static boolean sameReading(JsonMapper mapper, JavaType type, JsonNode doc, JsonNode known) {
    try {
      return reading(mapper, type, mapper.writeValueAsString(doc)).equals(known);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static JsonNode without(JsonNode s, List<List<Object>> paths) {
    JsonNode copy = s.deepCopy();
    for (List<Object> p : paths) {
      if (at(copy, p.subList(0, p.size() - 1)) instanceof ObjectNode parent) parent.remove((String) p.getLast());
    }
    return copy;
  }

  private static JsonNode at(JsonNode node, List<Object> path) {
    for (Object step : path) {
      if (node == null) return null;
      node = step instanceof Integer i ? node.get(i) : node.get((String) step);
    }
    return node;
  }

  /** Copies the field at {@code path} in {@code s} to the same place in {@code n}; whether it did. */
  private static boolean copy(JsonNode s, JsonNode n, List<Object> path, List<List<String>> keys) {
    JsonNode from = s;
    JsonNode to = n;
    for (Object step : path.subList(0, path.size() - 1)) {
      if (step instanceof Integer i) {
        JsonNode element = from.get(i);
        to = sameElement(element, to, keys);
        from = element;
      } else {
        from = from.get((String) step);
        to = to.get((String) step);
      }
      if (from == null || to == null) return false;
    }
    String name = (String) path.getLast();
    if (!(to instanceof ObjectNode target) || target.has(name)) return false;
    target.set(name, from.get(name).deepCopy());
    return true;
  }

  /** The element of {@code list} that is {@code element}: the one with the same key, if exactly one. */
  private static JsonNode sameElement(JsonNode element, JsonNode list, List<List<String>> keys) {
    if (element == null || !element.isObject() || list == null || !list.isArray()) return null;
    for (List<String> key : keys) {
      if (!key.stream().allMatch(f -> element.get(f) != null && element.get(f).isValueNode() && !element.get(f).isNull())) continue;
      JsonNode found = null;
      for (JsonNode candidate : list) {
        if (candidate.isObject() && key.stream().allMatch(f -> element.get(f).equals(candidate.get(f)))) {
          if (found != null) return null;
          found = candidate;
        }
      }
      return found;
    }
    return null;
  }

  private static List<Object> append(List<Object> path, Object step) {
    List<Object> out = new ArrayList<>(path.size() + 1);
    out.addAll(path);
    out.add(step);
    return out;
  }
}
