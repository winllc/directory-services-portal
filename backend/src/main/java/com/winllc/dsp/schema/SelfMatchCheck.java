package com.winllc.dsp.schema;

import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.model.AccessLevel;
import com.winllc.dsp.model.DirectoryDefinition;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.PermissionGrant;
import com.winllc.dsp.model.SelfMatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiPredicate;

/**
 * Attribute matching for self service ({@link SelfMatch.Attribute}) is only as strong as its
 * attributes: one users can change in self service lets them claim an entry that is not theirs
 * (a user who can edit {@code mail} sets it to a colleague's and matches the colleague's entry).
 * So matching is refused while either side is self-editable:
 *
 * <ul>
 *   <li>the entry attribute, in the definition's own form (the user edits the matched entry);
 *   <li>the user attribute (unless it is the user's DN), in the form of any definition with self
 *       service on (that is where a user can edit their own entry).
 * </ul>
 *
 * <p>and, unless it matches by the user's DN, while someone who is not an administrator can
 * change either side on other people's entries (P2-ENT-02): another definition of the same
 * directory that somebody has a write grant on, whose form lets its writers change
 *
 * <ul>
 *   <li>the entry attribute, on entries this definition may match (the bases overlap), when this
 *       definition's form then gives them something that form does not (an attribute it does not
 *       show, or a self-editable field it does not let them write): a writer sets a chosen
 *       entry's value to their own and becomes its "self" here;
 *   <li>the user attribute, on any sign-in account: a writer sets an account's value to someone
 *       else's, and that account is matched to the other's entry here.
 * </ul>
 *
 * A definition that matches by the user's DN (entries that name their user, such as a device's
 * assignee) is not refused: whoever may write that attribute decides whose the entry is, which is
 * what the attribute is for. Where those writers would get more through the definition's
 * self-service form than their own form gives them, the linter and the startup notices say so
 * ({@link #writersNote}), because they can then name themselves.
 *
 * <p>An installation can accept that second part ({@link Writers#trusted},
 * SELF_MATCH_TRUST_WRITERS). The form linter warns about all of it, before a form is saved; the
 * API says at startup which definitions are affected.
 */
public final class SelfMatchCheck {
  private SelfMatchCheck() {}

  private static String key(String attribute, SchemaIndex index) {
    String name = index == null ? attribute : index.primaryAttributeName(attribute);
    return name.toLowerCase(Locale.ROOT);
  }

  /**
   * {@link #key} for comparing a form field with an attribute that matching is done by: without
   * options. A field {@code mail;lang-en} writes values that a filter on {@code mail} finds, on
   * servers that know attribute options, so it counts as {@code mail}.
   */
  private static String matchKey(String attribute, SchemaIndex index) {
    String plain = attribute == null ? "" : attribute.trim();
    int option = plain.indexOf(';');
    return key(option < 0 ? plain : plain.substring(0, option), index);
  }

  private static boolean selfEditable(List<FormField> fields, String attribute, SchemaIndex index) {
    if (fields == null) return false;
    String wanted = matchKey(attribute, index);
    return fields.stream().anyMatch(f -> f.selfEditable() && !f.readOnly() && matchKey(f.attribute(), index).equals(wanted));
  }

  private static boolean selfService(DirectoryDefinition d) {
    return !d.readOnly() && d.selfMatch() != null && !(d.selfMatch() instanceof SelfMatch.None);
  }

  private static FormDefinition form(List<FormDefinition> forms, String id) {
    return forms.stream().filter(f -> f.id().equals(id)).findFirst().orElse(null);
  }

  /**
   * Who may write what, for the part of the check about writers other than administrators.
   *
   * @param grants every grant
   * @param sameDirectory compares directory references (aliases such as "default" resolved)
   * @param trusted the installation accepts that its writers can change matched attributes
   */
  public record Writers(List<PermissionGrant> grants, BiPredicate<String, String> sameDirectory, boolean trusted) {}

  /** Whether {@code field} of {@code form} is one a writer can set, on an existing entry or a new one. */
  private static boolean writable(FormDefinition form, FormField field) {
    return !field.readOnly() || (form.rdnAttribute() != null && field.attribute().equalsIgnoreCase(form.rdnAttribute()));
  }

  private static boolean writable(FormDefinition form, String attribute, SchemaIndex index) {
    if (form == null || form.fields() == null) return false;
    String wanted = key(attribute, index);
    return form.fields().stream().anyMatch(f -> writable(form, f) && key(f.attribute(), index).equals(wanted));
  }

  /** {@link #writable(FormDefinition, String, SchemaIndex)} for an attribute matching is done by (options left out). */
  private static boolean writesMatched(FormDefinition form, String attribute, SchemaIndex index) {
    if (form == null || form.fields() == null) return false;
    String wanted = matchKey(attribute, index);
    return form.fields().stream().anyMatch(f -> writable(form, f) && matchKey(f.attribute(), index).equals(wanted));
  }

  /** Whether someone who is not an administrator may write the definition: it has a write grant. */
  private static boolean writtenByOthers(DirectoryDefinition d, List<PermissionGrant> grants) {
    if (d.readOnly() || grants == null) return false;
    return grants.stream().anyMatch(g -> d.id().equals(g.definitionId()) && AccessLevel.parse(g.access()).atLeast(AccessLevel.WRITE));
  }

  /** Whether entries of one definition can be entries of the other: one base is the other's, or below it. */
  private static boolean overlap(DirectoryDefinition a, DirectoryDefinition b) {
    return Dns.depthBelow(a.baseDn(), b.baseDn()) >= 0 || Dns.depthBelow(b.baseDn(), a.baseDn()) >= 0;
  }

  /**
   * Whether being matched to an entry through {@code own} (self service) gives someone who writes
   * it through {@code other} anything more: an attribute {@code other} does not show, or a
   * self-editable field {@code other} does not let them write.
   */
  private static boolean gains(FormDefinition own, FormDefinition other, SchemaIndex index) {
    if (own == null || own.fields() == null) return false;
    if (other == null || other.fields() == null) return true;
    for (FormField f : own.fields()) {
      String wanted = key(f.attribute(), index);
      boolean shown = other.fields().stream().anyMatch(o -> key(o.attribute(), index).equals(wanted));
      if (!shown) return true;
      if (f.selfEditable() && !f.readOnly() && !writable(other, f.attribute(), index)) return true;
    }
    return false;
  }

  /**
   * What writers of {@code other} can change that {@code def} matches by: {attribute, side}, or
   * null. {@code ownForm} is {@code def}'s form.
   */
  private static String[] changedByWritersOf(DirectoryDefinition other, FormDefinition otherForm, DirectoryDefinition def, FormDefinition ownForm,
      SelfMatch.Attribute am, Writers writers, SchemaIndex index) {
    // By the user's DN: whoever may write the attribute that names the user decides whose the entry is (see writersNote).
    if (byDn(am)) return null;
    if (entrySide(other, otherForm, def, ownForm, am, writers, index)) return new String[] {am.entryAttribute(), "entry"};
    if (!otherWriters(other, def, writers)) return null;
    if (writesMatched(otherForm, am.userAttribute(), index)) return new String[] {am.userAttribute(), "user"};
    return null;
  }

  private static boolean byDn(SelfMatch.Attribute am) {
    return "dn".equalsIgnoreCase(am.userAttribute());
  }

  /** Whether {@code other} is another definition of {@code def}'s directory that someone other than an administrator writes. */
  private static boolean otherWriters(DirectoryDefinition other, DirectoryDefinition def, Writers writers) {
    // The definition's own writers already write every entry it can match, through the same form.
    if (other.id().equals(def.id()) || !writers.sameDirectory().test(other.directory(), def.directory())) return false;
    return writtenByOthers(other, writers.grants());
  }

  /**
   * Whether writers of {@code other} can set the entry attribute {@code def} matches by, on
   * entries it may match, and are then given more by {@code def}'s form than by their own.
   */
  private static boolean entrySide(DirectoryDefinition other, FormDefinition otherForm, DirectoryDefinition def, FormDefinition ownForm,
      SelfMatch.Attribute am, Writers writers, SchemaIndex index) {
    return otherWriters(other, def, writers) && overlap(other, def) && writesMatched(otherForm, am.entryAttribute(), index)
        && gains(ownForm, otherForm, index);
  }

  /**
   * For a definition that matches by the user's DN, which is never refused: who can name
   * themselves in its entries and get more through its self-service form than their own form
   * gives them; null when nobody (or it does not match that way, or {@code writers} is null).
   * Found in review of P2-ENT-02: a help desk that may set {@code manager} on people's entries can
   * name itself the manager of anyone, and then has what "my reports" gives a manager.
   */
  public static String writersNote(DirectoryDefinition def, List<DirectoryDefinition> definitions, List<FormDefinition> forms, SchemaIndex index,
      Writers writers) {
    if (!(def.selfMatch() instanceof SelfMatch.Attribute am) || writers == null || !byDn(am) || def.readOnly()) return null;
    FormDefinition own = form(forms, def.formId());
    for (DirectoryDefinition d : definitions) {
      if (entrySide(d, form(forms, d.formId()), def, own, am, writers, index)) {
        return "people with write access to \"" + d.name() + "\" can change \"" + am.entryAttribute() + "\", which names whose an entry is, and"
            + " its self-service form gives more than their own form does: they can name themselves in an entry and get that";
      }
    }
    return null;
  }

  /** As {@link #problem(DirectoryDefinition, List, List, SchemaIndex, Writers)}, without the part about other writers. */
  public static String problem(DirectoryDefinition def, List<DirectoryDefinition> definitions, List<FormDefinition> forms, SchemaIndex index) {
    return problem(def, definitions, forms, index, null);
  }

  /**
   * Why {@code def}'s attribute matching can't be trusted, or null when it can (or it doesn't match
   * by attribute). {@code writers}: null leaves out the part about writers other than administrators.
   */
  public static String problem(DirectoryDefinition def, List<DirectoryDefinition> definitions, List<FormDefinition> forms, SchemaIndex index,
      Writers writers) {
    String self = selfEditProblem(def, definitions, forms, index);
    if (self != null || writers == null || writers.trusted()) return self;
    return writersProblem(def, definitions, forms, index, writers);
  }

  /**
   * The part an installation can accept (SELF_MATCH_TRUST_WRITERS): what people with a write grant
   * on another definition can change that {@code def} matches by; null when nothing.
   */
  public static String writersProblem(DirectoryDefinition def, List<DirectoryDefinition> definitions, List<FormDefinition> forms, SchemaIndex index,
      Writers writers) {
    if (!(def.selfMatch() instanceof SelfMatch.Attribute am) || writers == null) return null;
    FormDefinition own = form(forms, def.formId());
    for (DirectoryDefinition d : definitions) {
      String[] changed = changedByWritersOf(d, form(forms, d.formId()), def, own, am, writers, index);
      if (changed == null) continue;
      return "people with write access to \"" + d.name() + "\" can change \"" + changed[0] + "\", "
          + ("entry".equals(changed[1]) ? "the attribute it matches entries by, on entries it may match"
              : "the attribute of a user's own entry it matches by, on other people's entries")
          + "; match by the DN or entryUUID, or make the field read-only in that form";
    }
    return null;
  }

  private static String selfEditProblem(DirectoryDefinition def, List<DirectoryDefinition> definitions, List<FormDefinition> forms, SchemaIndex index) {
    if (!(def.selfMatch() instanceof SelfMatch.Attribute am)) return null;
    FormDefinition own = form(forms, def.formId());
    if (!def.readOnly() && own != null && selfEditable(own.fields(), am.entryAttribute(), index)) {
      return "users can edit \"" + am.entryAttribute() + "\", the attribute it matches entries by, in self service";
    }
    if (!"dn".equalsIgnoreCase(am.userAttribute())) {
      for (DirectoryDefinition d : definitions) {
        FormDefinition f = selfService(d) ? form(forms, d.formId()) : null;
        if (f != null && selfEditable(f.fields(), am.userAttribute(), index)) {
          return "users can edit \"" + am.userAttribute() + "\", the attribute of their own entry it matches by, in self service (\""
              + d.name() + "\")";
        }
      }
    }
    return null;
  }

  /**
   * Form linter warnings: self-editable fields of the form {@code formId} (null for a new one) that
   * would turn off attribute matching in a definition.
   */
  public static List<String> lintWarnings(String formId, List<FormField> fields, List<DirectoryDefinition> definitions, SchemaIndex index) {
    return lintWarnings(formId, null, fields, definitions, List.of(), index, null);
  }

  /**
   * As above, and the fields its writers can change that would turn attribute matching off
   * (P2-ENT-02): {@code rdnAttribute} is the form's, {@code forms} the saved forms, {@code writers}
   * who may write what (null, or trusted: that part is left out).
   */
  public static List<String> lintWarnings(String formId, String rdnAttribute, List<FormField> fields, List<DirectoryDefinition> definitions,
      List<FormDefinition> forms, SchemaIndex index, Writers writers) {
    List<String> out = selfEditWarnings(formId, fields, definitions, index);
    if (writers == null || writers.trusted() || formId == null || fields == null) return out;
    // The form as it would be saved: only what the check reads.
    FormDefinition saved = new FormDefinition(formId, null, null, null, rdnAttribute, fields, null, null);
    for (DirectoryDefinition def : definitions) {
      if (!(def.selfMatch() instanceof SelfMatch.Attribute am)) continue;
      // This form is the writers' (what they can change) or the matching definition's own (what
      // being matched gives them). Only the first used to be looked at: a field added to the
      // definition's own form could turn its self service off without a warning here.
      boolean ownIsThis = formId.equals(def.formId());
      FormDefinition own = ownIsThis ? saved : form(forms, def.formId());
      for (DirectoryDefinition other : definitions) {
        boolean otherIsThis = formId.equals(other.formId());
        if (!otherIsThis && !ownIsThis) continue;
        FormDefinition otherForm = otherIsThis ? saved : form(forms, other.formId());
        if (byDn(am)) {
          if (def.readOnly() || !entrySide(other, otherForm, def, own, am, writers, index)) continue;
          out.add("People with write access to \"" + other.name() + "\" can change \"" + am.entryAttribute() + "\", and \"" + def.name()
              + "\" takes an entry to be the own entry of whoever that names: they can name themselves and get what its self-service"
              + " form gives beyond their own form. Self service stays on; make the field read-only for them if they should not decide that");
          break;
        }
        String[] changed = changedByWritersOf(other, otherForm, def, own, am, writers, index);
        // Its own form only decides the entry side (what being matched gives); the user side was there before this save.
        if (changed == null || (!otherIsThis && !"entry".equals(changed[1]))) continue;
        out.add("People with write access to \"" + other.name() + "\" can change \"" + changed[0] + "\"" + (otherIsThis ? " with this form" : "")
            + ", but \"" + def.name() + "\" finds a user's own entry by it: one of them could make another person's entry count as their own,"
            + " so self service there is refused until the field is read-only " + (otherIsThis ? "here" : "in the form of \"" + other.name() + "\"")
            + " or \"" + def.name() + "\" matches by the DN or entryUUID");
        break;
      }
    }
    return out;
  }

  private static List<String> selfEditWarnings(String formId, List<FormField> fields, List<DirectoryDefinition> definitions, SchemaIndex index) {
    List<String> out = new ArrayList<>();
    if (fields == null) return out;
    for (DirectoryDefinition d : definitions) {
      if (!(d.selfMatch() instanceof SelfMatch.Attribute am)) continue;
      if (formId != null && formId.equals(d.formId()) && !d.readOnly() && selfEditable(fields, am.entryAttribute(), index)) {
        out.add("\"" + am.entryAttribute() + "\" is editable in self service, but \"" + d.name() + "\" finds a user's own entry by it:"
            + " a user could claim another entry, so self service there is refused until the field is not self-editable");
      }
      if (!"dn".equalsIgnoreCase(am.userAttribute()) && selfEditable(fields, am.userAttribute(), index)) {
        out.add("\"" + am.userAttribute() + "\" is editable in self service, but \"" + d.name() + "\" matches users by it: a user could"
            + " claim another entry, so self service there is refused while a self-service form lets users edit it");
      }
    }
    return out;
  }
}
