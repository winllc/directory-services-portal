package com.winllc.dsp;

import static org.assertj.core.api.Assertions.assertThat;

import com.unboundid.ldap.sdk.schema.Schema;
import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.ldap.SchemaMapper;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.OptionItem;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.schema.FormLinter;
import com.winllc.dsp.schema.SchemaIndex;
import com.winllc.dsp.service.EntryChanged;
import com.winllc.dsp.service.FormValidator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HelpersTest {

  private static FormField field(String id, String attr, String widget, boolean multi, boolean required, boolean readOnly, boolean self, String format, DropdownSource dd) {
    return new FormField(id, attr, attr, null, widget, multi, required, readOnly, self, format, null, null, null, dd, null, null, null);
  }

  private static final FormDefinition FORM = new FormDefinition("f", "T", null, List.of("inetOrgPerson"), "uid", List.of(
      field("uid", "uid", "text", false, true, false, false, null, null),
      field("mail", "mail", "text", true, false, false, true, "email", null),
      field("dept", "departmentNumber", "dropdown", false, false, false, false, null,
          new DropdownSource.Static(List.of(new OptionItem("A", null), new OptionItem("B", null)))),
      field("badge", "acmeBadgeNumber", "text", false, false, true, false, null, null)), null, null);

  @Test
  void entryChangeActorIsTheUserAndTheApiClient() {
    SessionUser bob = new SessionUser("bob", "uid=bob,dc=x", "Bob", null, List.of(), false, "x509", "CN=Bob");
    assertThat(EntryChanged.Actor.of(bob, null)).isEqualTo(new EntryChanged.Actor("bob", "x509", null));
    assertThat(EntryChanged.Actor.of(bob, "tok-1")).isEqualTo(new EntryChanged.Actor("bob", "x509", "tok-1"));
    // No user (a change the system made): no username or sign-in method.
    assertThat(EntryChanged.Actor.of(null, null)).isEqualTo(new EntryChanged.Actor(null, null, null));
  }

  @Test
  void dnHelpersEscapeAndCompareSafely() {
    String dn = Dns.build("cn", "Smith, Jr. <x>", "ou=people,dc=example,dc=com");
    assertThat(Dns.rdnValue(dn)).isEqualTo("Smith, Jr. <x>");
    assertThat(Dns.equal("UID=Alice, OU=People,DC=Example,DC=com", "uid=alice,ou=people,dc=example,dc=com")).isTrue();
    assertThat(Dns.isUnder("uid=a,ou=people,dc=example,dc=com", "ou=people,dc=example,dc=com", true)).isTrue();
    assertThat(Dns.isUnder("ou=people,dc=example,dc=com", "ou=people,dc=example,dc=com", true)).isFalse();
    // An escaped comma in a value must not be mistaken for a namespace boundary.
    assertThat(Dns.isUnder("cn=x\\,ou=people,dc=evil,dc=example,dc=com", "ou=people,dc=example,dc=com", false)).isFalse();
    assertThat(Dns.depthBelow("uid=a,ou=people,dc=example,dc=com", "dc=example,dc=com")).isEqualTo(2);
    assertThat(Dns.isValid("not a dn")).isFalse();
  }

  @Test
  void parsesSchemaTextInSeveralFormats() {
    String ldif = """
        dn: cn=acme,cn=schema,cn=config
        olcAttributeTypes: {0}( 1.2.3.4.1 NAME 'fooAttr' DESC 'foo'
          SYNTAX 1.3.6.1.4.1.1466.115.121.1.15 )
        olcObjectClasses: {0}( 1.2.3.4.2 NAME 'fooClass' SUP top AUXILIARY MAY fooAttr )
        """;
    SchemaMapper.ParsedText parsed = SchemaMapper.parseText(ldif, "custom");
    assertThat(parsed.errors()).isEmpty();
    assertThat(parsed.attributeTypes().get(0).names()).containsExactly("fooAttr");
    assertThat(parsed.objectClasses().get(0).kind()).isEqualTo("AUXILIARY");
    assertThat(parsed.objectClasses().get(0).may()).containsExactly("fooAttr");

    String roundTrip = SchemaMapper.format(parsed.attributeTypes().get(0));
    assertThat(SchemaMapper.parseText("attributetype " + roundTrip, "custom").attributeTypes().get(0).desc()).isEqualTo("foo");

    SchemaMapper.ParsedText broken = SchemaMapper.parseText("attributetype ( 1.2.3 NAME 'x' SYNTAX ", "custom");
    assertThat(broken.errors()).isNotEmpty();
  }

  @Test
  void filterPlaceholdersAreFilledInOnce() {
    // A user name that is itself a placeholder stays a user name (SEC-12): before, {{dn}} in it was filled in too.
    java.util.Map<String, String> values = new java.util.LinkedHashMap<>();
    values.put("username", "{{dn}}");
    values.put("dn", "uid=ann,ou=people,dc=example,dc=com");
    assertThat(com.winllc.dsp.service.AuthService.template("(&(uid={{username}})(member={{dn}}))", values).toString())
        .isEqualTo("(&(uid={{dn}})(member=uid=ann,ou=people,dc=example,dc=com))");
    // Values are escaped, and a placeholder without a value stays as written.
    assertThat(com.winllc.dsp.service.AuthService.template("(cn={{username}}{{other}})", Map.of("username", "a*(b)")).toString())
        .isEqualTo("(cn=a\\2a\\28b\\29{{other}})");
  }

  @Test
  void ldifFoldedInsideAWordIsJoinedWithoutASpace() {
    // RFC 2849: a line break and the one space after it are removed, wherever the line was folded.
    String ldif = "dn: cn=acme,cn=schema,cn=config\n"
        + "olcAttributeTypes: {0}( 1.2.3.4.1 NAME 'fooAttr' DESC 'a long descri\n"
        + " ption' SYNTAX 1.3.6.1.4.1.1466.115.121.1.1\n"
        + " 5 )\n";
    SchemaMapper.ParsedText parsed = SchemaMapper.parseText(ldif, "custom");
    assertThat(parsed.errors()).isEmpty();
    assertThat(parsed.attributeTypes().get(0).desc()).isEqualTo("a long description");
    assertThat(parsed.attributeTypes().get(0).syntax()).isEqualTo("1.3.6.1.4.1.1466.115.121.1.15");
    // In a .schema file, an indented line continues the previous one between words.
    String schema = "attributetype ( 1.2.3.4.9 NAME 'barAttr'\n\tDESC 'bar'\n    SYNTAX 1.3.6.1.4.1.1466.115.121.1.15 )\n";
    SchemaMapper.ParsedText file = SchemaMapper.parseText(schema, "custom");
    assertThat(file.errors()).isEmpty();
    assertThat(file.attributeTypes().get(0).desc()).isEqualTo("bar");
  }

  @Test
  void validatesRequiredSingleValueFormatsAndOptions() {
    FormValidator.Result r = FormValidator.validate(FORM,
        Map.of("uid", List.of("a", "b"), "mail", List.of("nope"), "departmentNumber", "C"), FormValidator.Mode.CREATE, null);
    assertThat(r.errors()).containsOnlyKeys("uid", "mail", "departmentnumber");
  }

  @Test
  void dropsReadOnlyAndNonSelfEditableFields() {
    FormValidator.Result r = FormValidator.validate(FORM,
        Map.of("uid", "x", "mail", List.of("a@b.co"), "acmeBadgeNumber", "1", "evil", "x"), FormValidator.Mode.SELF, null);
    assertThat(r.errors()).isEmpty();
    assertThat(r.values()).isEqualTo(Map.of("mail", List.of("a@b.co")));
  }

  private static FormField patterned(String pattern) {
    return new FormField("code", "employeeNumber", "Code", null, "text", false, false, false, false, null, pattern, null, null, null, null,
        null, null);
  }

  /**
   * P2-SEC-01: a stored pattern whose lookbehinds no time limit stops is not run: the field is saved
   * without that check (it held a request thread for minutes on a twelve-character value), and
   * saving the form asks for another pattern.
   */
  @Test
  void aStoredPatternNoBudgetStopsIsNotApplied() {
    String hostile = "(?<!\\zb{0,30})";
    for (int k = 1; k < 30; k++) hostile = "(?<!" + hostile + "\\zb{0,30})";
    FormField stored = patterned(hostile + "b");
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
      assertThat(FormValidator.validateField(stored, List.of("Sales (EMEA)"), null)).isNull();
      assertThat(FormValidator.validateField(stored, List.of("John Smith"), null)).isNull();
      assertThat(FormValidator.validateField(stored, List.of("x".repeat(4000)), null)).isNull();
      // As a form pattern is matched (anchored): this one ran for more than 30 s on a value of 4,096 characters.
      FormField anchored = patterned(".*(?<!(?<!(?<!\\zb{0,1000})\\zb{0,1000})\\zb{0,1000})");
      assertThat(FormValidator.validateField(anchored, List.of("a".repeat(4096)), null)).isNull();
    });
    FormLinter.Lint lint = FormLinter.lint("T", List.of("inetOrgPerson"), "uid", List.of(FORM.fields().get(0), stored), null);
    assertThat(lint.errors()).anyMatch(e -> e.contains("Code") && e.contains("inside another lookaround"));
    // An ordinary lookbehind is applied, as before.
    FormField ordinary = patterned("[a-z]+(?<!x)");
    assertThat(FormValidator.validateField(ordinary, List.of("abc"), null)).isNull();
    assertThat(FormValidator.validateField(ordinary, List.of("abx"), null)).contains("does not match");
    assertThat(FormLinter.lint("T", List.of("inetOrgPerson"), "uid", List.of(FORM.fields().get(0), ordinary), null).errors()).isEmpty();
  }

  /** ENT-07: a form pattern is checked when the form is saved, compiled once, and matched with a budget. */
  @Test
  void formPatternsAreCheckedWhenSavedAndStoredOnesKeepWorking() {
    FormField safe = patterned("[A-Z]{2}\\d{4}");
    assertThat(FormValidator.validateField(safe, List.of("AB1234"), null)).isNull();
    assertThat(FormValidator.validateField(safe, List.of("ab1234"), null)).contains("does not match");
    assertThat(FormValidator.validateField(safe, List.of("A".repeat(5000)), null)).contains("too long to check");
    // Saved before the checks existed: still used as written (with the budget), so entries can still be edited.
    FormField stored = patterned("(\\w*)+");
    assertThat(FormValidator.validateField(stored, List.of("abc"), null)).isNull();
    assertThat(FormValidator.validateField(stored, List.of("a-b"), null)).contains("does not match");
    // Saving the form again asks for a pattern the budget can stop.
    FormLinter.Lint lint = FormLinter.lint("T", List.of("inetOrgPerson"), "uid", List.of(FORM.fields().get(0), stored), null);
    assertThat(lint.errors()).anyMatch(e -> e.contains("Code") && e.contains("can match nothing"));
    assertThat(FormLinter.lint("T", List.of("inetOrgPerson"), "uid", List.of(FORM.fields().get(0), safe), null).errors()).isEmpty();
  }

  @Test
  void lintsFormsAgainstTheSchema() throws Exception {
    SchemaIndex index = new SchemaIndex(SchemaMapper.toSnapshot(Schema.getDefaultStandardSchema(), "cn=schema"));
    List<FormField> fields = new java.util.ArrayList<>(FORM.fields());
    fields.add(field("dn2", "displayName", "text", true, false, false, false, null, null));
    FormLinter.Lint lint = FormLinter.lint("T", List.of("inetOrgPerson"), "uid", fields, index);
    assertThat(lint.errors()).anyMatch(e -> e.contains("SINGLE-VALUE"));
    assertThat(lint.warnings()).anyMatch(w -> w.contains("sn"));
    assertThat(lint.warnings()).anyMatch(w -> w.contains("acmeBadgeNumber"));
  }
}
