package com.winllc.dsp.web;

import com.winllc.dsp.model.DirectoryEntry;
import org.springframework.http.ResponseEntity;

/** Entry versions over HTTP: the {@code ETag} of an entry read, the {@code If-Match} of a save (ENT-11). */
public final class EntityTags {
  private EntityTags() {}

  /** The entry with its version as a (strong) ETag, for a later {@code If-Match}. */
  public static ResponseEntity<DirectoryEntry> withEtag(DirectoryEntry e) {
    return e.version() == null ? ResponseEntity.ok(e) : ResponseEntity.ok().eTag("\"" + e.version() + "\"").body(e);
  }

  /**
   * The version an {@code If-Match} header names (one entity tag, quoted, optionally weak); null
   * without the header. {@code *} asks only that the entry exist, which a save checks anyway.
   */
  public static String ifMatch(String header) {
    if (header == null || header.isBlank() || header.trim().equals("*")) return null;
    String v = header.trim();
    if (v.startsWith("W/")) v = v.substring(2);
    if (v.contains(",")) throw ApiException.badRequest("If-Match names one version of the entry");
    if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
    if (v.isEmpty() || v.length() > 64) throw ApiException.badRequest("Invalid If-Match");
    return v;
  }
}
