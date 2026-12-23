package com.winllc.dsp.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An LDAP entry. Attribute names are lower-cased; values are always lists of strings.
 * {@code version}, when set, identifies the values as read (an entry read for editing carries it,
 * and a save may name it in {@code If-Match} to refuse overwriting a change made meanwhile).
 */
public record DirectoryEntry(String dn, Map<String, List<String>> attributes, @JsonInclude(JsonInclude.Include.NON_NULL) String version) {
  public DirectoryEntry(String dn, Map<String, List<String>> attributes) {
    this(dn, attributes, null);
  }

  public DirectoryEntry withVersion(String version) {
    return new DirectoryEntry(dn, attributes, version);
  }

  public List<String> values(String attribute) {
    String key = keyOf(attribute);
    return key == null ? List.of() : attributes.get(key);
  }

  private static final String BINARY = ";binary";

  /**
   * The key this entry holds {@code attribute} under, or null when it has none: the name itself
   * or, failing that, the name with or without the {@code ;binary} option. A directory answers a
   * request for {@code userCertificate} with {@code userCertificate;binary} where its schema
   * requires the binary transfer (RFC 4522; OpenLDAP), and with the plain name elsewhere (Active
   * Directory), so one field name has to find both (P2-ENT-12).
   */
  public String keyOf(String attribute) {
    String key = attribute.toLowerCase(Locale.ROOT);
    if (attributes.containsKey(key)) return key;
    String other = key.endsWith(BINARY) ? key.substring(0, key.length() - BINARY.length()) : key.indexOf(';') < 0 ? key + BINARY : null;
    return other != null && attributes.containsKey(other) ? other : null;
  }

  /** {@code attribute} as this entry was read with it (see {@link #keyOf}), to write it under the same name. */
  public String nameAsRead(String attribute) {
    String key = keyOf(attribute);
    if (key == null || key.length() == attribute.length()) return attribute;
    return key.length() > attribute.length() ? attribute + BINARY : attribute.substring(0, attribute.length() - BINARY.length());
  }

  public String first(String attribute) {
    List<String> v = values(attribute);
    return v.isEmpty() ? null : v.get(0);
  }
}
