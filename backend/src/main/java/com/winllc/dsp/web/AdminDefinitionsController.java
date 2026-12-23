package com.winllc.dsp.web;

import com.winllc.dsp.audit.AuditLog;
import com.winllc.dsp.license.LicensedFeature;
import com.winllc.dsp.license.RequiresFeature;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.service.EntryService;
import com.winllc.dsp.store.ConfigStore;
import com.winllc.dsp.web.dto.DefinitionInput;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiresFeature(LicensedFeature.FORM_BUILDER)
@RequestMapping("/api/admin/definitions")
public class AdminDefinitionsController {
  private final ConfigStore store;
  private final AuditLog audit;
  private final com.winllc.dsp.ldap.Directories directories;
  private final com.winllc.dsp.service.Memberships memberships;

  private final com.winllc.dsp.schema.SchemaService schema;

  public AdminDefinitionsController(ConfigStore store, AuditLog audit, com.winllc.dsp.ldap.Directories directories,
      com.winllc.dsp.service.Memberships memberships, com.winllc.dsp.schema.SchemaService schema) {
    this.store = store;
    this.audit = audit;
    this.directories = directories;
    this.memberships = memberships;
    this.schema = schema;
  }

  /**
   * The schema of the definition's directory, to recognize a password attribute by an alias or OID
   * too; null when it can't be read now (the check is then by name).
   */
  private com.winllc.dsp.schema.SchemaIndex index(String directory) {
    try {
      return schema.mergedIndex(directories.canonicalId(directory));
    } catch (RuntimeException e) {
      return null;
    }
  }

  private AuditLog.Draft event(String action, DirectoryDefinition before, DirectoryDefinition after) {
    DirectoryDefinition def = after != null ? after : before;
    return audit.event(action).target("definition", def.id(), def.name()).definition(def.id()).directory(def.directory())
        .changes(audit.diff(before, after, Set.of("id", "createdAt", "updatedAt")));
  }

  private static final String FILTER_TESTS_PASSWORD = "Password attributes can't be used in a filter";

  private void check(DefinitionInput in, String id) {
    if (store.snapshot().forms.stream().noneMatch(f -> f.id().equals(in.formId()))) {
      throw ApiException.badRequest("Unknown form", Map.of("formId", "Unknown form"));
    }
    if (store.snapshot().definitions.stream().anyMatch(d -> d.slug().equals(in.slug()) && !d.id().equals(id))) {
      throw ApiException.badRequest("Another directory already uses that slug", Map.of("slug", "Already in use"));
    }
    EntryService.assertDefinitionShape(in.baseDn(), in.scope(), in.createContainers());
    // Password attributes are never shown, so never listed or searched: a search would test their values.
    Map<String, String> hidden = new java.util.LinkedHashMap<>();
    if (in.listAttributes().stream().anyMatch(EntryService::isHidden)) hidden.put("listAttributes", "Not a password attribute");
    if (in.searchAttributes().stream().anyMatch(EntryService::isHidden)) hidden.put("searchAttributes", "Not a password attribute");
    if (EntryService.isHidden(in.titleAttribute())) hidden.put("titleAttribute", "Not a password attribute");
    if (!hidden.isEmpty()) throw ApiException.badRequest("A password attribute can't be listed or searched", hidden);
    if (directories.find(in.directory()).isEmpty()) {
      throw ApiException.badRequest("Unknown LDAP directory", Map.of("directory", "No directory \"" + in.directory() + "\" is configured"));
    }
    // Nor tested by a filter: which entries a list shows would answer questions about the values (P2-ENT-09).
    com.winllc.dsp.schema.SchemaIndex index = index(in.directory());
    Map<String, String> filters = new java.util.LinkedHashMap<>();
    if (EntryService.hiddenIn(in.filter(), index) != null) filters.put("filter", FILTER_TESTS_PASSWORD);
    if (in.groups() != null) {
      if (EntryService.hiddenIn(in.groups().requestFilter(), index) != null) filters.put("groups.requestFilter", FILTER_TESTS_PASSWORD);
      if (EntryService.hiddenIn(in.groups().openFilter(), index) != null) filters.put("groups.openFilter", FILTER_TESTS_PASSWORD);
    }
    if (!filters.isEmpty()) throw ApiException.badRequest("The filter uses an attribute that can't be searched on", filters);
    // A directory the license doesn't enable can't be given new definitions (403, multi-directory).
    directories.require(in.directory());
    checkGroups(in);
    checkExpiry(in);
  }

  /** Entry expiry needs a date field and a DN field (the sponsor) in the form. */
  private void checkExpiry(DefinitionInput in) {
    if (in.expiry() == null || in.expiry().cleaned() == null) return;
    com.winllc.dsp.model.EntryExpiry x = in.expiry().cleaned();
    com.winllc.dsp.model.FormDefinition form = store.snapshot().forms.stream().filter(f -> f.id().equals(in.formId())).findFirst().orElseThrow();
    java.util.function.Function<String, com.winllc.dsp.model.FormField> field = a -> form.fields().stream()
        .filter(f -> f.attribute().equalsIgnoreCase(a)).findFirst().orElse(null);
    com.winllc.dsp.model.FormField date = field.apply(x.dateAttribute());
    if (date == null || !"date".equals(date.format())) {
      throw ApiException.badRequest("The end date must be a date field of the form", Map.of("expiry.dateAttribute", "Pick a field with the format date"));
    }
    com.winllc.dsp.model.FormField sponsor = field.apply(x.sponsorAttribute());
    boolean dnValued = sponsor != null && ("dn".equals(sponsor.format())
        || (sponsor.dropdown() instanceof com.winllc.dsp.model.DropdownSource.Ldap l && "dn".equalsIgnoreCase(l.valueAttribute())));
    if (!dnValued) {
      throw ApiException.badRequest("The sponsor must be a DN field of the form", Map.of("expiry.sponsorAttribute", "Pick a field holding a DN (format dn, or a directory drop down of DNs)"));
    }
    if ("readonly".equals(in.mode())) {
      throw ApiException.badRequest("Sponsors extend entries, so the directory can't be read only", Map.of("expiry.dateAttribute", "Needs a read/write directory"));
    }
  }

  /**
   * Group access needs a writable definition whose form has the member field, and an owner attribute
   * other than it (a field of the form too, when owners may change owners). The attribute naming
   * the owners of organizational units is on those entries, not on the form: only password
   * attributes are refused.
   */
  private void checkGroups(DefinitionInput in) {
    if (in.groups() == null || !in.groups().enabled()) return;
    if ("readonly".equals(in.mode())) {
      throw ApiException.badRequest("Group access needs a read/write directory", Map.of("groups.enabled", "Approved requests change the group, so the directory can't be read only"));
    }
    com.winllc.dsp.model.FormDefinition form = store.snapshot().forms.stream().filter(f -> f.id().equals(in.formId())).findFirst().orElseThrow();
    com.winllc.dsp.model.FormField member;
    try {
      member = memberships.field(form, in.groups().memberAttribute());
    } catch (ApiException e) {
      throw ApiException.badRequest(e.getMessage(), Map.of("groups.memberAttribute", e.getMessage()));
    }
    String owner = in.groups().cleaned().ownerAttributeOrDefault();
    if (owner.equalsIgnoreCase(member.attribute())) {
      throw ApiException.badRequest("The owner attribute can't be the member attribute", Map.of("groups.ownerAttribute", "Must differ from the member attribute"));
    }
    if (in.groups().ownersManage() && form.fields().stream().noneMatch(f -> f.multiValued() && f.attribute().equalsIgnoreCase(owner))) {
      throw ApiException.badRequest("Owners can only change owners the form holds",
          Map.of("groups.ownersManageOwners", "The form needs a multi-valued field for the owner attribute (" + owner + ")"));
    }
    String containerOwner = in.groups().containerOwner();
    if (containerOwner != null && EntryService.isHidden(containerOwner)) {
      throw ApiException.badRequest("A password attribute can't name owners", Map.of("groups.containerOwnerAttribute", "Not a password attribute"));
    }
  }

  private DirectoryDefinition build(DefinitionInput in, String id, String createdAt, String updatedAt) {
    return new DirectoryDefinition(id, in.name().trim(), in.slug(), blank(in.description()), in.formId(), in.baseDn().trim(), in.scope(),
        blank(in.filter()), in.mode(), in.everyoneCanRead(), in.listAttributes(), in.searchAttributes(), in.titleAttribute(),
        in.createContainers(), in.selfMatch(), blank(in.icon()), createdAt, updatedAt, directories.canonicalId(in.directory()),
        in.groups() == null ? null : in.groups().cleaned(), in.expiry() == null ? null : in.expiry().cleaned());
  }

  private static String blank(String s) {
    return s == null || s.isBlank() ? null : s.trim();
  }

  @GetMapping
  public List<DirectoryDefinition> list() {
    return store.snapshot().definitions;
  }

  @PostMapping
  public ResponseEntity<DirectoryDefinition> create(@Valid @RequestBody DefinitionInput in) {
    check(in, null);
    String now = Instant.now().toString();
    DirectoryDefinition def = build(in, "def-" + UUID.randomUUID(), now, now);
    store.update(d -> d.definitions.add(def));
    event("definition.create", null, def).success();
    return ResponseEntity.status(HttpStatus.CREATED).body(def);
  }

  @PutMapping("/{id}")
  public DirectoryDefinition update(@PathVariable String id, @Valid @RequestBody DefinitionInput in) {
    check(in, id);
    AtomicReference<DirectoryDefinition> previous = new AtomicReference<>();
    DirectoryDefinition saved = store.update(d -> {
      for (int i = 0; i < d.definitions.size(); i++) {
        if (d.definitions.get(i).id().equals(id)) {
          previous.set(d.definitions.get(i));
          DirectoryDefinition next = build(in, id, d.definitions.get(i).createdAt(), Instant.now().toString());
          d.definitions.set(i, next);
          return next;
        }
      }
      throw ApiException.notFound("Definition not found");
    });
    event("definition.update", previous.get(), saved).success();
    return saved;
  }

  /** Deleting a definition also removes its permission grants. */
  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(@PathVariable String id) {
    AtomicReference<Integer> grantsRemoved = new AtomicReference<>(0);
    DirectoryDefinition removed = store.update(d -> {
      DirectoryDefinition def = d.definitions.stream().filter(x -> x.id().equals(id)).findFirst()
          .orElseThrow(() -> ApiException.notFound("Definition not found"));
      d.definitions.remove(def);
      int before = d.grants.size();
      // Also grants an earlier release stored under the slug (they never applied).
      d.grants.removeIf(g -> g.definitionId().equals(def.id()) || g.definitionId().equals(def.slug()));
      grantsRemoved.set(before - d.grants.size());
      return def;
    });
    event("definition.delete", removed, null).detail("grantsRemoved", grantsRemoved.get()).success();
    return ResponseEntity.noContent().build();
  }
}
