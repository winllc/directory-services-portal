package com.winllc.dsp.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The entry list cache stays within its size, and a change to one directory drops only its lists. */
class EntryListCacheTest {
  static List<String> entries(int n) {
    List<String> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) out.add("uid=u" + i + ",dc=example,dc=com");
    return out;
  }

  static EntryListCache.Key key(String user, String filter) {
    return new EntryListCache.Key(user, null, filter, "cn", "asc");
  }

  @Test
  void theLeastRecentlyUsedListsGoOnceTheDnsHeldPassTheLimit() {
    EntryListCache cache = new EntryListCache();
    int each = EntryListCache.MAX_DNS / 4;
    for (int i = 0; i < 4; i++) cache.put(key("alice", "f" + i), entries(each), false, "default");
    assertThat(cache.held()).isEqualTo(EntryListCache.MAX_DNS);
    // f0 is used again, so f1 is the one that goes.
    assertThat(cache.get(key("alice", "f0"))).isNotNull();
    cache.put(key("alice", "f4"), entries(10), false, "default");
    assertThat(cache.get(key("alice", "f1"))).isNull();
    assertThat(cache.get(key("alice", "f0"))).isNotNull();
    assertThat(cache.held()).isLessThanOrEqualTo(EntryListCache.MAX_DNS);
    // A result larger than the whole cache is not kept at all.
    cache.put(key("bob", "huge"), entries(EntryListCache.MAX_DNS + 1), false, "default");
    assertThat(cache.get(key("bob", "huge"))).isNull();
    // Another user's key is another list.
    assertThat(cache.get(key("bob", "f0"))).isNull();
  }

  @Test
  void aChangeDropsTheListsOfItsDirectoryOnly() {
    EntryListCache cache = new EntryListCache();
    cache.put(key("alice", "a"), entries(3), false, "default");
    cache.put(key("alice", "b"), entries(3), false, "lab");
    cache.changed(new EntryChanged(EntryChanged.UPDATE, "def-staff", "form-person", "uid=u1,dc=example,dc=com", null, "U1", List.of(), false,
        new EntryChanged.Actor("erin", "password", null), "default"));
    assertThat(cache.get(key("alice", "a"))).isNull();
    assertThat(cache.get(key("alice", "b"))).isNotNull();
    assertThat(cache.held()).isEqualTo(3);
  }

  @Test
  void theBaseCheckIsKeptUntilAChange() {
    EntryListCache cache = new EntryListCache();
    EntryListCache.Search search = new EntryListCache.Search(null, "(objectClass=person)");
    assertThat(cache.baseOutside(search)).isFalse();
    cache.markBaseOutside(search);
    assertThat(cache.baseOutside(search)).isTrue();
    assertThat(cache.baseOutside(new EntryListCache.Search(null, "(objectClass=*)"))).isFalse();
    cache.changed(new EntryChanged(EntryChanged.UPDATE, "def-staff", "form-person", "uid=u1,dc=example,dc=com", null, "U1", List.of(), false,
        new EntryChanged.Actor("erin", "password", null), "lab"));
    assertThat(cache.baseOutside(search)).isFalse();
  }
}
