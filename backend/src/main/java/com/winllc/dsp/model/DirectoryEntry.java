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
    List<String> v = attributes.get(attribute.toLowerCase(Locale.ROOT));
    return v == null ? List.of() : v;
  }

  public String first(String attribute) {
    List<String> v = values(attribute);
    return v.isEmpty() ? null : v.get(0);
  }
}
