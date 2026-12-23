package com.winllc.dsp.schema;

import com.winllc.dsp.model.AttributeTypeDef;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.ObjectClassDef;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Structural and schema checks for forms. Errors block saving; warnings are advisory. */
public final class FormLinter {
  private FormLinter() {}

  private static final java.util.regex.Pattern ATTRIBUTE = java.util.regex.Pattern.compile(com.winllc.dsp.model.Patterns.ATTRIBUTE_OR_DN);

  /** Settings of a directory-search drop down that would make it fail or return nothing useful. */
  static void lintDirectorySearch(FormField f, DropdownSource.Ldap l, SchemaIndex index, List<String> errors, List<String> warnings) {
    String name = "Drop down \"" + f.label() + "\"";
    if (l.baseDn() == null || l.baseDn().isBlank()) errors.add(name + " needs a search base");
    for (String a : l.templateAttributes()) {
      if (!ATTRIBUTE.matcher(a).matches()) errors.add(name + ": \"{" + a + "}\" in the label template is not an attribute name");
    }
    if (l.searchAttributes() != null && l.searchAttributes().stream().anyMatch(a -> a.equalsIgnoreCase("dn"))) {
      errors.add(name + ": the entry DN can't be searched; pick attributes");
    }
    // A password attribute as a value, label, description, sort or search attribute would show or
    // test password values (a substring search is an oracle on the hashes).
    List<String> roles = new ArrayList<>();
    roles.add(l.labelAttribute());
    roles.add(l.valueAttribute());
    if (l.descriptionAttribute() != null) roles.add(l.descriptionAttribute());
    if (l.sortAttribute() != null) roles.add(l.sortAttribute());
    if (l.searchAttributes() != null) roles.addAll(l.searchAttributes());
    roles.addAll(l.templateAttributes());
    for (String a : new java.util.LinkedHashSet<>(roles)) {
      if (a != null && (index != null ? com.winllc.dsp.service.EntryService.isHidden(a, index) : com.winllc.dsp.service.EntryService.isHidden(a))) {
        errors.add(name + ": \"" + a + "\" is a password attribute and can't be listed or searched");
      }
    }
    // Nor may the drop-down's filter test one: which options it offers would answer questions about the values (P2-ENT-09).
    String tested = com.winllc.dsp.service.EntryService.hiddenIn(l.filter(), index);
    if (tested != null) {
      errors.add(name + ": the filter tests " + (com.winllc.dsp.ldap.Filters.EVERY_ATTRIBUTE.equals(tested) ? "every attribute" : "\"" + tested + "\"")
          + "; password attributes can't be used in a filter");
    }
    if ("exact".equals(l.match()) && l.minCharsOrDefault() > 0 && l.searchMode()) {
      // Fine, but worth knowing: exact matching needs the whole value typed.
      warnings.add(name + " matches exactly: users must type a whole value");
    }
    if (!l.searchMode() && l.limitOrDefault() > 1000) {
      warnings.add(name + " loads up to " + l.limitOrDefault() + " options at once; consider \"Search as you type\"");
    }
    if (index != null) {
      java.util.Set<String> used = new java.util.LinkedHashSet<>();
      used.add(l.labelAttribute());
      if (!l.valueIsDn()) used.add(l.valueAttribute());
      if (l.descriptionAttribute() != null) used.add(l.descriptionAttribute());
      if (l.sortAttribute() != null && !"dn".equalsIgnoreCase(l.sortAttribute())) used.add(l.sortAttribute());
      if (l.searchAttributes() != null) used.addAll(l.searchAttributes());
      for (String a : l.templateAttributes()) if (!"dn".equalsIgnoreCase(a)) used.add(a);
      for (String a : used) {
        if (ATTRIBUTE.matcher(a).matches() && index.attribute(a) == null) warnings.add(name + " uses \"" + a + "\", which is not in the schema");
      }
    }
  }

  public record Lint(List<String> errors, List<String> warnings) {}

  public static Lint lint(String name, List<String> objectClasses, String rdnAttribute, List<FormField> fields, SchemaIndex index) {
    List<String> errors = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    if (name == null || name.isBlank()) errors.add("Form name is required");
    if (objectClasses == null || objectClasses.isEmpty()) errors.add("At least one object class is required");
    if (fields == null || fields.isEmpty()) errors.add("At least one field is required");
    List<String> classes = objectClasses == null ? List.of() : objectClasses;
    List<FormField> fs = fields == null ? List.of() : fields;

    Set<String> seen = new HashSet<>();
    for (FormField f : fs) {
      String key = f.attribute().toLowerCase(Locale.ROOT);
      if (!seen.add(key)) errors.add("Attribute \"" + f.attribute() + "\" is used by more than one field");
      if (f.dropdownWidget()) {
        DropdownSource dd = f.dropdown();
        if (dd == null) errors.add("Drop down \"" + f.label() + "\" has no option source");
        else if (dd instanceof DropdownSource.Static s && s.options().isEmpty() && !f.allowsCustomValues()) {
          errors.add("Drop down \"" + f.label() + "\" has no options");
        }
        else if (dd instanceof DropdownSource.Ldap l) lintDirectorySearch(f, l, index, errors, warnings);
      }
      if (f.pattern() != null && !f.pattern().isEmpty()) {
        try {
          // The checks every new pattern must pass: one the time budget can't stop is refused here.
          com.winllc.dsp.util.SafeRegex.compile(f.pattern(), true, false);
        } catch (IllegalArgumentException e) {
          errors.add("Field \"" + f.label() + "\" has an invalid pattern: " + e.getMessage());
        }
      }
      if (index != null) {
        AttributeTypeDef at = index.attribute(f.attribute());
        if (at == null) {
          warnings.add("Attribute \"" + f.attribute() + "\" is not defined in the schema");
        } else {
          if (f.multiValued() && index.isSingleValue(f.attribute())) {
            errors.add("\"" + f.attribute() + "\" is SINGLE-VALUE in the schema and cannot be multi-valued");
          }
          if (at.noUserModification() && !f.readOnly()) {
            warnings.add("\"" + f.attribute() + "\" is NO-USER-MODIFICATION; consider making the field read only");
          }
        }
      }
    }
    if (rdnAttribute == null || rdnAttribute.isBlank()) {
      errors.add("A naming (RDN) attribute is required");
    } else if (fs.stream().noneMatch(f -> f.attribute().equalsIgnoreCase(rdnAttribute))) {
      errors.add("The naming attribute \"" + rdnAttribute + "\" must be one of the form fields");
    }

    if (index != null && !classes.isEmpty()) {
      List<String> unknown = classes.stream().filter(c -> index.objectClass(c) == null).toList();
      if (!unknown.isEmpty()) warnings.add("Unknown object class(es): " + String.join(", ", unknown));
      List<ObjectClassDef> expanded = index.expandClasses(classes);
      if (!expanded.isEmpty() && expanded.stream().noneMatch(c -> "STRUCTURAL".equals(c.kind()))) {
        warnings.add("No STRUCTURAL object class selected; the directory will reject new entries");
      }
      SchemaIndex.ClassAttributes ca = index.classAttributes(classes);
      Set<String> fieldPrimary = new HashSet<>();
      for (FormField f : fs) fieldPrimary.add(index.primaryAttributeName(f.attribute()).toLowerCase(Locale.ROOT));
      List<String> missing = ca.must().stream().filter(m -> !fieldPrimary.contains(m.toLowerCase(Locale.ROOT))).toList();
      if (!missing.isEmpty()) warnings.add("Required by the object classes but not in the form: " + String.join(", ", missing));
      boolean extensible = expanded.stream().anyMatch(c -> c.names().stream().anyMatch(n -> n.equalsIgnoreCase("extensibleObject")));
      if (!extensible) {
        Set<String> allowed = new HashSet<>();
        ca.must().forEach(a -> allowed.add(a.toLowerCase(Locale.ROOT)));
        ca.may().forEach(a -> allowed.add(a.toLowerCase(Locale.ROOT)));
        for (FormField f : fs) {
          if (index.attribute(f.attribute()) != null && !allowed.contains(index.primaryAttributeName(f.attribute()).toLowerCase(Locale.ROOT))) {
            warnings.add("\"" + f.attribute() + "\" is not allowed by the selected object classes");
          }
        }
      }
    }
    return new Lint(errors, warnings);
  }
}
