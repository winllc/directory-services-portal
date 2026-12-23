package com.winllc.dsp.groups;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.LDAPException;
import com.winllc.dsp.audit.AuditJson;
import com.winllc.dsp.cluster.Cluster;
import com.winllc.dsp.cluster.SharedJsonList;
import com.winllc.dsp.config.PortalProperties;
import com.winllc.dsp.util.LogSafe;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The end dates of the memberships the portal granted for a limited time: one record per
 * (definition, group, member). Alone they are kept in {@value #FILE} in the data directory; with
 * the shared database in {@code dsp_group_membership_expiry} (Flyway V13), where a file written
 * before the database was configured is imported once. Members without a record have no end date
 * as far as the portal knows (added elsewhere, or before there were end dates).
 *
 * <p>In the file, records are found through an index kept beside the list (by record, by group and
 * by member, each DN normalized once), so adding 1,000 members to a group among 20,000 records no
 * longer compares every record with every member, parsing their DNs each time (GRP-03). In the
 * database, the rows of one call are written in one batch and one transaction (GRP-24).
 */
@Component
public class MembershipExpiries {
  private static final Logger log = LoggerFactory.getLogger(MembershipExpiries.class);
  static final String FILE = "group-membership-expiries.json";
  /** The shared document that says the file was imported into the table. */
  static final String IMPORTED = "group-membership-expiries-imported";
  private static final String COLUMNS = "definition_id, group_dn, group_name, member, expires_on, granted_by, granted_at, last_attempt, member_id";

  /**
   * {@code member} (the value the group's member attribute holds) belongs to {@code groupDn} until
   * the end of {@code until} (a day, UTC, as {@code yyyy-MM-dd}). {@code grantedBy}: who set the
   * date; {@code lastAttempt}: when removing the member last failed; {@code memberId}: the
   * member's stable id in the directory ("attribute=value": entryUUID, nsUniqueId or objectGUID),
   * by which the end date follows a member renamed or moved outside the portal (P2-GRP-05; null
   * when not known, or the member value is not a DN).
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Expiry(String definitionId, String groupDn, String groupName, String member, String until, String grantedBy, String grantedAt,
      String lastAttempt, String memberId) {

    public Expiry(String definitionId, String groupDn, String groupName, String member, String until, String grantedBy, String grantedAt,
        String lastAttempt) {
      this(definitionId, groupDn, groupName, member, until, grantedBy, grantedAt, lastAttempt, null);
    }

    public LocalDate untilDate() {
      return LocalDate.parse(until);
    }

    Expiry attempted(String at) {
      return new Expiry(definitionId, groupDn, groupName, member, until, grantedBy, grantedAt, at, memberId);
    }

    /** The same end date for the member under another value (their entry was renamed). */
    public Expiry withMember(String value) {
      return new Expiry(definitionId, groupDn, groupName, value, until, grantedBy, grantedAt, lastAttempt, memberId);
    }

    /** The same end date in the group under another DN (it, or an entry above it, was renamed). */
    public Expiry withGroup(String dn, String name) {
      return new Expiry(definitionId, dn, name, member, until, grantedBy, grantedAt, lastAttempt, memberId);
    }

    public Expiry withMemberId(String id) {
      return new Expiry(definitionId, groupDn, groupName, member, until, grantedBy, grantedAt, lastAttempt, id);
    }
  }

  /** A record's keys in the file's index: its DNs normalized once. */
  private record Keys(String record, String group, String member, String anyMember) {
    static Keys of(Expiry e) {
      return of(e, normal(e.groupDn()));
    }

    static Keys of(Expiry e, String normalGroup) {
      String group = e.definitionId() + "\n" + normalGroup;
      String member = normal(e.member());
      return new Keys(group + "\n" + member, group, e.definitionId() + "\n" + member, member);
    }
  }

  /**
   * The file's records indexed, for one version of the list ({@code source}, compared by
   * identity). A record that is in the previous version keeps its keys, so a change only
   * normalizes the DNs of the records it brings.
   */
  private record Index(List<Expiry> source, Map<Expiry, Keys> keys, Map<String, Expiry> byRecord, Map<String, List<Expiry>> byGroup,
      Map<String, List<Expiry>> byMember, Map<String, List<Expiry>> byAnyMember) {
    static final Index EMPTY = new Index(null, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

    static Index of(List<Expiry> list, Index previous) {
      Map<Expiry, Keys> keys = new IdentityHashMap<>(list.size());
      Map<String, Expiry> byRecord = new HashMap<>(list.size() * 2);
      Map<String, List<Expiry>> byGroup = new HashMap<>();
      Map<String, List<Expiry>> byMember = new HashMap<>();
      Map<String, List<Expiry>> byAnyMember = new HashMap<>();
      // A group's records share its DN: each spelling is normalized once.
      Map<String, String> groups = new HashMap<>();
      for (Expiry e : list) {
        Keys k = previous.keys().get(e);
        if (k == null) k = Keys.of(e, groups.computeIfAbsent(e.groupDn(), MembershipExpiries::normal));
        keys.put(e, k);
        // A file edited by hand may hold a record twice: the last one counts, as a change replaces both.
        byRecord.put(k.record(), e);
        byGroup.computeIfAbsent(k.group(), x -> new ArrayList<>()).add(e);
        byMember.computeIfAbsent(k.member(), x -> new ArrayList<>()).add(e);
        byAnyMember.computeIfAbsent(k.anyMember(), x -> new ArrayList<>()).add(e);
      }
      return new Index(list, keys, byRecord, byGroup, byMember, byAnyMember);
    }
  }

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final SharedJsonList<Expiry> file;
  private final Cluster cluster;
  private volatile Index index = Index.EMPTY;

  public MembershipExpiries(PortalProperties props, JsonMapper mapper, Cluster cluster) {
    this.cluster = cluster;
    Path path = Path.of(props.getDataDir()).toAbsolutePath().resolve(FILE);
    if (cluster.shared()) {
      this.jdbc = cluster.jdbc();
      this.tx = cluster.tx();
      this.file = null;
      importFile(path, mapper, cluster);
    } else {
      this.jdbc = null;
      this.tx = null;
      this.file = new SharedJsonList<>("group-membership-expiries", path, mapper, cluster, new TypeReference<List<Expiry>>() {});
    }
  }

  /** The index of the file's current records (built again only after a change). */
  private Index index() {
    return indexOf(file.list());
  }

  /**
   * The index of a list: the stored one, or the copy a change works on. Either is kept, as the
   * next index reuses its keys (the copy holds the stored records themselves, and the stored list
   * after the change holds the copy's), so a change normalizes only the DNs of the records it adds.
   */
  private Index indexOf(List<Expiry> list) {
    Index current = index;
    if (current.source() == list) return current;
    Index next = Index.of(list, current);
    index = next;
    return next;
  }

  /** The records' keys as one string: the records of a call, in the file or the database. */
  private static String recordKey(String definitionId, String groupDn, String member) {
    return definitionId + "\n" + normal(groupDn) + "\n" + normal(member);
  }

  /** Removes the given records (compared by identity) from the list, in one pass. */
  private static boolean removeAll(List<Expiry> list, Collection<Expiry> records) {
    if (records.isEmpty()) return false;
    Set<Expiry> gone = Collections.newSetFromMap(new IdentityHashMap<>());
    gone.addAll(records);
    return list.removeIf(gone::contains);
  }

  /** A DN in its normalized form; another value (a login name) in lower case. */
  static String normal(String value) {
    try {
      return new DN(value).toNormalizedString();
    } catch (LDAPException e) {
      return value.toLowerCase(Locale.ROOT);
    }
  }

  private static String groupKey(String definitionId, String groupDn) {
    return AuditJson.sha256Hex(definitionId + "\n" + normal(groupDn));
  }

  private static String memberKey(String definitionId, String member) {
    return AuditJson.sha256Hex(definitionId + "\n" + normal(member));
  }

  private static String id(String definitionId, String groupDn, String member) {
    return AuditJson.sha256Hex(definitionId + "\n" + normal(groupDn) + "\n" + normal(member));
  }

  private static Timestamp ts(String instant) {
    return instant == null ? null : Timestamp.from(Instant.parse(instant));
  }

  private static String instant(ResultSet rs, String column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant().truncatedTo(ChronoUnit.MILLIS).toString();
  }

  private static Expiry row(ResultSet rs, int i) throws SQLException {
    return new Expiry(rs.getString("definition_id"), rs.getString("group_dn"), rs.getString("group_name"), rs.getString("member"),
        rs.getDate("expires_on").toLocalDate().toString(), rs.getString("granted_by"), instant(rs, "granted_at"), instant(rs, "last_attempt"),
        rs.getString("member_id"));
  }

  // A record written without the member's stable id (an end date changed) keeps the one already stored.
  private static final String UPSERT = "DO UPDATE SET group_dn = EXCLUDED.group_dn, group_name = EXCLUDED.group_name, member = EXCLUDED.member, "
      + "expires_on = EXCLUDED.expires_on, granted_by = EXCLUDED.granted_by, granted_at = EXCLUDED.granted_at, last_attempt = EXCLUDED.last_attempt, "
      + "member_id = COALESCE(EXCLUDED.member_id, dsp_group_membership_expiry.member_id)";

  /** Writes the records in one batch and one transaction ({@code onConflict}: what an existing row gets). */
  private void insert(Collection<Expiry> records, String onConflict) {
    List<Object[]> rows = new ArrayList<>(records.size());
    for (Expiry e : records) {
      rows.add(new Object[] {id(e.definitionId(), e.groupDn(), e.member()), groupKey(e.definitionId(), e.groupDn()),
          memberKey(e.definitionId(), e.member()), e.definitionId(), e.groupDn(), e.groupName(), e.member(), Date.valueOf(e.untilDate()),
          e.grantedBy(), ts(e.grantedAt()), ts(e.lastAttempt()), e.memberId()});
    }
    tx.executeWithoutResult(status -> jdbc.batchUpdate("INSERT INTO dsp_group_membership_expiry (id, group_key, member_key, " + COLUMNS
        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) " + onConflict, rows));
  }

  /** Imports the file of an installation that ran alone before, once (recorded in a shared document). */
  private void importFile(Path path, JsonMapper mapper, Cluster cluster) {
    try {
      if (!Files.exists(path) || cluster.documents().get(IMPORTED).exists()) return;
      List<Expiry> stored = mapper.readValue(Files.readString(path, StandardCharsets.UTF_8), new TypeReference<List<Expiry>>() {});
      // Another replica importing at the same time writes the same rows.
      insert(stored, "DO NOTHING");
      cluster.documents().createIfAbsent(IMPORTED, "{\"records\":" + stored.size() + "}");
      log.info("Imported {} into the shared database", path);
    } catch (IOException | RuntimeException e) {
      log.error("Could not import {}: {}", path, LogSafe.of(e.getMessage()));
    }
  }

  private void change(Consumer<List<Expiry>> change) {
    try {
      file.change(change);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Records (or replaces) the end dates of memberships; of two records for one membership, the last counts. */
  public void set(List<Expiry> records) {
    if (records.isEmpty()) return;
    if (jdbc != null) {
      insert(records, UPSERT);
      return;
    }
    // Keyed before the change: the DNs are normalized outside the store's lock.
    Map<String, Expiry> incoming = new LinkedHashMap<>();
    for (Expiry e : records) {
      String key = recordKey(e.definitionId(), e.groupDn(), e.member());
      incoming.remove(key);
      incoming.put(key, e);
    }
    change(list -> {
      Index in = indexOf(list);
      List<Expiry> replaced = new ArrayList<>();
      for (Map.Entry<String, Expiry> e : incoming.entrySet()) {
        Expiry old = in.byRecord().get(e.getKey());
        if (old == null) continue;
        replaced.add(old);
        // A record written without the member's stable id (an end date changed) keeps the one already stored.
        if (e.getValue().memberId() == null && old.memberId() != null) e.setValue(e.getValue().withMemberId(old.memberId()));
      }
      removeAll(list, replaced);
      list.addAll(incoming.values());
    });
  }

  /** Stores the members' stable ids ({@link Expiry#memberId}) with the records that are still there, as given. */
  public void identify(Map<Expiry, String> ids) {
    if (ids.isEmpty()) return;
    if (jdbc != null) {
      List<Object[]> rows = new ArrayList<>(ids.size());
      ids.forEach((e, id) -> rows.add(new Object[] {id, id(e.definitionId(), e.groupDn(), e.member())}));
      tx.executeWithoutResult(status -> jdbc.batchUpdate("UPDATE dsp_group_membership_expiry SET member_id = ? WHERE id = ?", rows));
      return;
    }
    Map<String, String> byKey = new HashMap<>();
    ids.forEach((e, id) -> byKey.put(recordKey(e.definitionId(), e.groupDn(), e.member()), id));
    change(list -> {
      Index in = indexOf(list);
      Map<Expiry, Expiry> changed = new IdentityHashMap<>();
      byKey.forEach((key, id) -> {
        Expiry current = in.byRecord().get(key);
        if (current != null && !id.equals(current.memberId())) changed.put(current, current.withMemberId(id));
      });
      if (!changed.isEmpty()) list.replaceAll(x -> changed.getOrDefault(x, x));
    });
  }

  /** Forgets a membership's end date (the membership ended, or has no end any more). */
  public void clear(String definitionId, String groupDn, String member) {
    clear(definitionId, groupDn, List.of(member));
  }

  /** Forgets the end dates of these members of a group. */
  public void clear(String definitionId, String groupDn, Collection<String> members) {
    if (members.isEmpty()) return;
    if (jdbc != null) {
      List<Object[]> ids = members.stream().map(m -> new Object[] {id(definitionId, groupDn, m)}).toList();
      tx.executeWithoutResult(status -> jdbc.batchUpdate("DELETE FROM dsp_group_membership_expiry WHERE id = ?", ids));
      return;
    }
    String group = definitionId + "\n" + normal(groupDn);
    List<String> keys = members.stream().map(m -> group + "\n" + normal(m)).toList();
    if (keys.stream().noneMatch(index().byRecord()::containsKey)) return;
    change(list -> {
      Index in = indexOf(list);
      removeAll(list, keys.stream().map(in.byRecord()::get).filter(x -> x != null).toList());
    });
  }

  /**
   * Removes a record as it was read (same end date): false when it changed or went meanwhile, so
   * one caller only acts on it.
   */
  public boolean remove(Expiry e) {
    if (jdbc != null) {
      return jdbc.update("DELETE FROM dsp_group_membership_expiry WHERE id = ? AND expires_on = ?", id(e.definitionId(), e.groupDn(), e.member()),
          Date.valueOf(e.untilDate())) > 0;
    }
    String key = recordKey(e.definitionId(), e.groupDn(), e.member());
    Expiry seen = index().byRecord().get(key);
    if (seen == null || !seen.until().equals(e.until())) return false;
    boolean[] removed = {false};
    change(list -> {
      Expiry current = indexOf(list).byRecord().get(key);
      removed[0] = current != null && current.until().equals(e.until()) && removeAll(list, List.of(current));
    });
    return removed[0];
  }

  /**
   * Runs {@code task} as the only replica acting on this record now: false, without running it,
   * when another replica is. The task reads the record again before it acts, so one that finds
   * the record gone or changed does nothing (P2-GRP-18).
   */
  public boolean exclusively(Expiry e, Runnable task) {
    if (jdbc == null) {
      task.run();
      return true;
    }
    return cluster.runExclusively("dsp-membership-end:" + id(e.definitionId(), e.groupDn(), e.member()), task);
  }

  /** Notes that removing the member failed at {@code at} (it is tried again later). */
  public void attempted(Expiry e, Instant at) {
    String when = at.truncatedTo(ChronoUnit.MILLIS).toString();
    if (jdbc != null) {
      jdbc.update("UPDATE dsp_group_membership_expiry SET last_attempt = ? WHERE id = ?", ts(when), id(e.definitionId(), e.groupDn(), e.member()));
      return;
    }
    String key = recordKey(e.definitionId(), e.groupDn(), e.member());
    if (index().byRecord().get(key) == null) return;
    change(list -> {
      Expiry current = indexOf(list).byRecord().get(key);
      if (current != null) list.replaceAll(x -> x == current ? x.attempted(when) : x);
    });
  }

  public Expiry find(String definitionId, String groupDn, String member) {
    if (jdbc != null) {
      List<Expiry> rows = jdbc.query("SELECT " + COLUMNS + " FROM dsp_group_membership_expiry WHERE id = ?", MembershipExpiries::row,
          id(definitionId, groupDn, member));
      return rows.isEmpty() ? null : rows.get(0);
    }
    return index().byRecord().get(recordKey(definitionId, groupDn, member));
  }

  /** The end dates recorded for a group's members. */
  public List<Expiry> ofGroup(String definitionId, String groupDn) {
    if (jdbc != null) {
      return jdbc.query("SELECT " + COLUMNS + " FROM dsp_group_membership_expiry WHERE group_key = ?", MembershipExpiries::row,
          groupKey(definitionId, groupDn));
    }
    return List.copyOf(index().byGroup().getOrDefault(definitionId + "\n" + normal(groupDn), List.of()));
  }

  /** The end dates recorded for one member, in a definition's groups. */
  public List<Expiry> ofMember(String definitionId, String member) {
    if (jdbc != null) {
      return jdbc.query("SELECT " + COLUMNS + " FROM dsp_group_membership_expiry WHERE member_key = ?", MembershipExpiries::row,
          memberKey(definitionId, member));
    }
    return List.copyOf(index().byMember().getOrDefault(definitionId + "\n" + normal(member), List.of()));
  }

  /** The end dates recorded for one member, in every definition's groups (to follow a rename). */
  public List<Expiry> ofMemberAnywhere(String member) {
    if (jdbc != null) {
      List<String> definitions = jdbc.queryForList("SELECT DISTINCT definition_id FROM dsp_group_membership_expiry", String.class);
      List<Expiry> out = new ArrayList<>();
      for (String definition : definitions) out.addAll(ofMember(definition, member));
      return out;
    }
    return List.copyOf(index().byAnyMember().getOrDefault(normal(member), List.of()));
  }

  /** Every record, a group's together. */
  public List<Expiry> all() {
    if (jdbc != null) return jdbc.query("SELECT " + COLUMNS + " FROM dsp_group_membership_expiry ORDER BY group_key, id", MembershipExpiries::row);
    return file.list();
  }

  /** Removes every record (tests reset the portal's state with it). */
  public void clearAll() {
    if (jdbc != null) {
      jdbc.update("DELETE FROM dsp_group_membership_expiry");
      return;
    }
    change(List::clear);
  }
}
