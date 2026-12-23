package com.winllc.dsp.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.PermissionGrant;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * P2-ENT-02: which definitions' attribute matching people with a write grant elsewhere can
 * undermine, and which are left alone (the rule itself; SelfMatchTakeoverTest has the requests).
 */
class SelfMatchCheckTest {
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private static DirectoryDefinition definition(String id, String formId, String baseDn, String mode, String selfMatch) {
    String json = "{\"id\":\"" + id + "\",\"name\":\"" + id + "\",\"slug\":\"" + id + "\",\"formId\":\"" + formId + "\",\"baseDn\":\"" + baseDn
        + "\",\"scope\":\"sub\",\"mode\":\"" + mode + "\",\"everyoneCanRead\":false" + (selfMatch == null ? "" : ",\"selfMatch\":" + selfMatch) + "}";
    return MAPPER.readValue(json, DirectoryDefinition.class);
  }

  /** Fields as "attribute", "attribute:self" (self-editable) or "attribute:ro" (read-only). */
  private static FormDefinition form(String id, String rdn, String... fields) {
    StringBuilder json = new StringBuilder("{\"id\":\"" + id + "\",\"name\":\"" + id + "\",\"objectClasses\":[\"top\"],\"rdnAttribute\":\"" + rdn + "\",\"fields\":[");
    for (int i = 0; i < fields.length; i++) {
      String[] f = fields[i].split(":");
      boolean self = f.length > 1 && f[1].equals("self");
      boolean readOnly = f.length > 1 && f[1].equals("ro");
      json.append(i == 0 ? "" : ",").append("{\"id\":\"f").append(i).append("\",\"attribute\":\"").append(f[0]).append("\",\"label\":\"").append(f[0])
          .append("\",\"widget\":\"text\",\"multiValued\":false,\"required\":false,\"readOnly\":").append(readOnly).append(",\"selfEditable\":").append(self).append("}");
    }
    return MAPPER.readValue(json.append("]}").toString(), FormDefinition.class);
  }

  private static PermissionGrant grant(String definitionId, String access) {
    return new PermissionGrant("g-" + definitionId, definitionId, "group", "cn=helpdesk,ou=groups,dc=example,dc=com", "helpdesk", access, null);
  }

  private static SelfMatchCheck.Writers writers(PermissionGrant... grants) {
    return new SelfMatchCheck.Writers(List.of(grants), Objects::equals, false);
  }

  private static final String BY_BADGE = "{\"type\":\"attribute\",\"entryAttribute\":\"employeeNumber\",\"userAttribute\":\"employeeNumber\"}";
  private static final String BY_OWNER_BADGE = "{\"type\":\"attribute\",\"entryAttribute\":\"owner\",\"userAttribute\":\"employeeNumber\"}";
  private static final String BY_ASSIGNEE = "{\"type\":\"attribute\",\"entryAttribute\":\"owner\",\"userAttribute\":\"dn\"}";
  private static final String PEOPLE = "ou=people,dc=example,dc=com";
  private static final String ASSETS = "ou=assets,dc=example,dc=com";

  private static String problem(DirectoryDefinition def, List<DirectoryDefinition> definitions, List<FormDefinition> forms, SelfMatchCheck.Writers writers) {
    return SelfMatchCheck.problem(def, definitions, forms, null, writers);
  }

  @Test
  void writersOfTheMatchedEntriesAreRefusedOnlyWhereTheyGainSomething() {
    DirectoryDefinition mine = definition("my-assets", "form-mine", ASSETS, "readwrite", BY_OWNER_BADGE);
    DirectoryDefinition desk = definition("assets", "form-desk", "dc=example,dc=com", "readwrite", null);
    FormDefinition deskForm = form("form-desk", "cn", "cn", "owner", "description");
    List<DirectoryDefinition> definitions = List.of(mine, desk);

    // The self-service form shows nothing the help desk's form doesn't, and lets a user write nothing its writers can't.
    FormDefinition subset = form("form-mine", "cn", "cn:ro", "owner:ro", "description:self");
    assertThat(problem(mine, definitions, List.of(subset, deskForm), writers(grant("assets", "write")))).isNull();
    // The very same form: nothing gained either.
    DirectoryDefinition sameForm = definition("my-assets", "form-desk", ASSETS, "readwrite", BY_OWNER_BADGE);
    assertThat(problem(sameForm, List.of(sameForm, desk), List.of(deskForm), writers(grant("assets", "write")))).isNull();

    // A self-editable field the help desk's form doesn't let its writers write, or an attribute it doesn't show: refused.
    FormDefinition more = form("form-mine", "cn", "cn:ro", "owner:ro", "description:self", "seeAlso:self");
    assertThat(problem(mine, definitions, List.of(more, deskForm), writers(grant("assets", "write"))))
        .contains("people with write access to \"assets\" can change \"owner\", the attribute it matches entries by");
    FormDefinition shows = form("form-mine", "cn", "cn:ro", "owner:ro", "serialNumber:ro");
    assertThat(problem(mine, definitions, List.of(shows, deskForm), writers(grant("assets", "write")))).contains("can change \"owner\"");

    // Not while those writers can't write it: a read grant, a read-only definition, a read-only field, another subtree, another directory.
    assertThat(problem(mine, definitions, List.of(more, deskForm), writers(grant("assets", "read")))).isNull();
    assertThat(problem(mine, definitions, List.of(more, deskForm), writers())).isNull();
    DirectoryDefinition readOnly = definition("assets", "form-desk", "dc=example,dc=com", "readonly", null);
    assertThat(problem(mine, List.of(mine, readOnly), List.of(more, deskForm), writers(grant("assets", "write")))).isNull();
    FormDefinition ownerFixed = form("form-desk", "cn", "cn", "owner:ro", "description");
    assertThat(problem(mine, definitions, List.of(more, ownerFixed), writers(grant("assets", "write")))).isNull();
    DirectoryDefinition elsewhere = definition("assets", "form-desk", "ou=printers,dc=example,dc=com", "readwrite", null);
    assertThat(problem(mine, List.of(mine, elsewhere), List.of(more, deskForm), writers(grant("assets", "write")))).isNull();
    DirectoryDefinition otherDirectory = MAPPER.readValue(
        MAPPER.writeValueAsString(desk).replace("\"id\":\"assets\"", "\"id\":\"assets\",\"directory\":\"branch\""), DirectoryDefinition.class);
    assertThat(problem(mine, List.of(mine, otherDirectory), List.of(more, deskForm), writers(grant("assets", "write")))).isNull();
  }

  @Test
  void writersOfAccountsAreRefusedWhateverTheForm() {
    DirectoryDefinition records = definition("records", "form-record", "ou=records,dc=example,dc=com", "readwrite", BY_BADGE);
    DirectoryDefinition staff = definition("staff", "form-staff", PEOPLE, "readwrite", null);
    FormDefinition record = form("form-record", "cn", "cn:ro", "employeeNumber:ro", "description:self");
    FormDefinition staffForm = form("form-staff", "uid", "uid", "cn", "employeeNumber");
    List<DirectoryDefinition> definitions = List.of(records, staff);
    assertThat(problem(records, definitions, List.of(record, staffForm), writers(grant("staff", "write"))))
        .contains("people with write access to \"staff\" can change \"employeeNumber\", the attribute of a user's own entry it matches by");
    // Read-only there, or nobody but administrators writes it: matching stays on.
    FormDefinition fixed = form("form-staff", "uid", "uid", "cn", "employeeNumber:ro");
    assertThat(problem(records, definitions, List.of(record, fixed), writers(grant("staff", "write")))).isNull();
    assertThat(problem(records, definitions, List.of(record, staffForm), writers())).isNull();
    // The attribute a new entry is named by counts as writable (a writer creates an account with a chosen value), even when read-only afterwards.
    DirectoryDefinition byUid = definition("records", "form-record", "ou=records,dc=example,dc=com", "readwrite",
        "{\"type\":\"attribute\",\"entryAttribute\":\"employeeNumber\",\"userAttribute\":\"uid\"}");
    FormDefinition uidFixed = form("form-staff", "uid", "uid:ro", "cn");
    assertThat(problem(byUid, List.of(byUid, staff), List.of(record, uidFixed), writers(grant("staff", "write")))).contains("can change \"uid\"");
  }

  @Test
  void matchingByTheUsersDnIsLeftAlone() {
    // Whoever may write the attribute that names the user decides whose the entry is: that is what it is for.
    DirectoryDefinition mine = definition("my-assets", "form-mine", ASSETS, "readwrite", BY_ASSIGNEE);
    DirectoryDefinition desk = definition("assets", "form-desk", ASSETS, "readwrite", null);
    FormDefinition more = form("form-mine", "cn", "cn:ro", "owner:ro", "seeAlso:self");
    FormDefinition deskForm = form("form-desk", "cn", "cn", "owner");
    assertThat(problem(mine, List.of(mine, desk), List.of(more, deskForm), writers(grant("assets", "write")))).isNull();
  }

  /**
   * Found in review: matching by the user's DN is not refused, but nothing said that writers of
   * the naming attribute can name themselves and so get what the self-service form gives beyond
   * their own. The startup notice and the form linter now say it.
   */
  @Test
  void matchingByTheUsersDnSaysWhoCanNameThemselves() {
    DirectoryDefinition mine = definition("my-assets", "form-mine", ASSETS, "readwrite", BY_ASSIGNEE);
    DirectoryDefinition desk = definition("assets", "form-desk", ASSETS, "readwrite", null);
    FormDefinition more = form("form-mine", "cn", "cn:ro", "owner:ro", "seeAlso:self");
    FormDefinition same = form("form-mine", "cn", "cn:ro", "owner:ro");
    FormDefinition deskForm = form("form-desk", "cn", "cn", "owner");
    List<DirectoryDefinition> definitions = List.of(mine, desk);
    SelfMatchCheck.Writers helpDesk = writers(grant("assets", "write"));

    assertThat(SelfMatchCheck.writersNote(mine, definitions, List.of(more, deskForm), null, helpDesk))
        .contains("people with write access to \"assets\" can change \"owner\"").contains("can name themselves");
    // Nothing to say where they gain nothing, cannot write the attribute, or nobody but administrators writes there.
    assertThat(SelfMatchCheck.writersNote(mine, definitions, List.of(same, deskForm), null, helpDesk)).isNull();
    assertThat(SelfMatchCheck.writersNote(mine, definitions, List.of(more, form("form-desk", "cn", "cn", "owner:ro")), null, helpDesk)).isNull();
    assertThat(SelfMatchCheck.writersNote(mine, definitions, List.of(more, deskForm), null, writers())).isNull();
    // A definition that matches by another attribute has problems, not notes.
    DirectoryDefinition byBadge = definition("my-assets", "form-mine", ASSETS, "readwrite", BY_OWNER_BADGE);
    assertThat(SelfMatchCheck.writersNote(byBadge, List.of(byBadge, desk), List.of(more, deskForm), null, helpDesk)).isNull();

    // The linter: on the writers' form and on the definition's own, and it does not say "refused".
    for (String saved : List.of("form-desk", "form-mine")) {
      FormDefinition edited = saved.equals("form-desk") ? deskForm : more;
      List<String> warnings = SelfMatchCheck.lintWarnings(saved, "cn", edited.fields(), definitions, List.of(more, deskForm), null, helpDesk);
      assertThat(warnings).as(saved).singleElement().asString().contains("can name themselves").contains("Self service stays on").doesNotContain("refused");
    }
  }

  /** Found in review: a field written as {@code employeeNumber;lang-en} writes values that a filter on {@code employeeNumber} finds. */
  @Test
  void anAttributeWithOptionsCountsAsTheAttribute() {
    DirectoryDefinition records = definition("records", "form-record", "ou=records,dc=example,dc=com", "readwrite", BY_BADGE);
    DirectoryDefinition staff = definition("staff", "form-staff", PEOPLE, "readwrite", null);
    FormDefinition record = form("form-record", "cn", "cn:ro", "employeeNumber:ro", "description:self");
    FormDefinition withOption = form("form-staff", "uid", "uid", "cn", "employeeNumber;lang-en");
    assertThat(problem(records, List.of(records, staff), List.of(record, withOption), writers(grant("staff", "write"))))
        .contains("people with write access to \"staff\" can change \"employeeNumber\"");
    // And in self service itself (the first-pass rule).
    FormDefinition selfOption = form("form-record", "cn", "cn:ro", "employeeNumber;x-own:self");
    assertThat(SelfMatchCheck.problem(records, List.of(records, staff), List.of(selfOption, withOption), null)).contains("users can edit");
  }

  /**
   * Found in review: the linter looked only at definitions that use the form being saved as the
   * writers' form. A field added to the matching definition's own form (so that being matched
   * gives its writers more) turned self service off with only a line in the log at the next start.
   */
  @Test
  void theFormLinterAlsoWarnsOnTheMatchingDefinitionsOwnForm() {
    DirectoryDefinition mine = definition("my-assets", "form-mine", ASSETS, "readwrite", BY_OWNER_BADGE);
    DirectoryDefinition desk = definition("assets", "form-desk", "dc=example,dc=com", "readwrite", null);
    FormDefinition deskForm = form("form-desk", "cn", "cn", "owner", "description");
    FormDefinition subset = form("form-mine", "cn", "cn:ro", "owner:ro", "description:self");
    FormDefinition more = form("form-mine", "cn", "cn:ro", "owner:ro", "description:self", "seeAlso:self");
    List<DirectoryDefinition> definitions = List.of(mine, desk);
    SelfMatchCheck.Writers helpDesk = writers(grant("assets", "write"));
    assertThat(SelfMatchCheck.lintWarnings("form-mine", "cn", subset.fields(), definitions, List.of(subset, deskForm), null, helpDesk)).isEmpty();
    assertThat(SelfMatchCheck.lintWarnings("form-mine", "cn", more.fields(), definitions, List.of(subset, deskForm), null, helpDesk))
        .singleElement().asString().contains("People with write access to \"assets\" can change \"owner\", but \"my-assets\" finds a user's own entry by it")
        .contains("refused until the field is read-only in the form of \"assets\"");
  }

  @Test
  void anInstallationThatTrustsItsWritersIsNotRefusedButStillTold() {
    DirectoryDefinition records = definition("records", "form-record", "ou=records,dc=example,dc=com", "readwrite", BY_BADGE);
    DirectoryDefinition staff = definition("staff", "form-staff", PEOPLE, "readwrite", null);
    List<FormDefinition> forms = List.of(form("form-record", "cn", "cn:ro"), form("form-staff", "uid", "uid", "employeeNumber"));
    SelfMatchCheck.Writers trusted = new SelfMatchCheck.Writers(List.of(grant("staff", "write")), Objects::equals, true);
    assertThat(SelfMatchCheck.problem(records, List.of(records, staff), forms, null, trusted)).isNull();
    assertThat(SelfMatchCheck.writersProblem(records, List.of(records, staff), forms, null, writers(grant("staff", "write")))).isNotNull();
    // What users can edit themselves is refused all the same.
    List<FormDefinition> selfEditable = List.of(form("form-record", "cn", "cn:ro", "employeeNumber:self"), forms.get(1));
    assertThat(SelfMatchCheck.problem(records, List.of(records, staff), selfEditable, null, trusted)).contains("users can edit");
  }

  @Test
  void theFormLinterWarnsAboutTheFormBeingSaved() {
    DirectoryDefinition records = definition("records", "form-record", "ou=records,dc=example,dc=com", "readwrite", BY_BADGE);
    DirectoryDefinition staff = definition("staff", "form-staff", PEOPLE, "readwrite", null);
    FormDefinition record = form("form-record", "cn", "cn:ro");
    FormDefinition edited = form("form-staff", "uid", "uid", "employeeNumber");
    List<String> warnings = SelfMatchCheck.lintWarnings("form-staff", "uid", edited.fields(), List.of(records, staff), List.of(record), null,
        writers(grant("staff", "write")));
    assertThat(warnings).singleElement().asString()
        .contains("People with write access to \"staff\" can change \"employeeNumber\" with this form, but \"records\" finds a user's own entry by it");
    // Not for a new form (no definition uses it yet), nor once the field is read-only.
    assertThat(SelfMatchCheck.lintWarnings(null, "uid", edited.fields(), List.of(records, staff), List.of(record), null, writers(grant("staff", "write"))))
        .isEmpty();
    FormDefinition fixed = form("form-staff", "uid", "uid", "employeeNumber:ro");
    assertThat(SelfMatchCheck.lintWarnings("form-staff", "uid", fixed.fields(), List.of(records, staff), List.of(record), null,
        writers(grant("staff", "write")))).isEmpty();
  }
}
