package com.winllc.dsp.web.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;

/** Bodies for entry create/update. Values are strings, lists of strings or null, keyed by attribute. */
public final class EntryRequests {
  private EntryRequests() {}

  public record Create(@Size(max = 1024) String parentDn, @NotNull Map<String, Object> values) {}

  /**
   * {@code expected}, optional: for each attribute in {@code values}, the values it held when the
   * editor opened the entry. A save over an attribute changed since is refused; a member list is
   * changed by the editor's own additions and removals, keeping anyone else's (ENT-11).
   */
  public record Update(@NotNull Map<String, Object> values, Map<String, List<String>> expected) {}
}
