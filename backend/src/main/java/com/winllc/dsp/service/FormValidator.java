package com.winllc.dsp.service;

import com.winllc.dsp.ldap.Dns;
import com.winllc.dsp.model.DropdownSource;
import com.winllc.dsp.model.FormDefinition;
import com.winllc.dsp.model.FormField;
import com.winllc.dsp.model.OptionItem;
import com.winllc.dsp.util.SafeRegex;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Server-side validation of submitted entry values against a form. Mirrors the client-side
 * rules in {@code shared/src/validation.ts} so users see the same messages in both places.
 */
public final class FormValidator {
  private FormValidator() {}

  public enum Mode { CREATE, UPDATE, SELF }

  public record Result(Map<String, List<String>> values, Map<String, String> errors) {}

  /*
   * The e-mail and phone formats are scans that accept exactly what these expressions accept:
   *   e-mail  ^[^\s@]+@[^\s@]+\.[^\s@]+$
   *   phone   ^\+?[0-9 ()./-]{3,}(\s*(x|ext\.?)\s*\d+)?$   (case-insensitive, ASCII)
   * The expressions themselves took time quadratic in the length of a value they refused: every
   * split of a long run between two of their parts was tried (5.8 s of CPU for one 40,000-character
   * e-mail value). shared/src/validation.ts has the same scans for the browser.
   */

  /** Java's {@code \s}: the six ASCII whitespace characters. */
  private static boolean space(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
  }

  /** No whitespace, one "@" with something before it, and a "." inside the domain (not its first or last character). */
  static boolean isEmail(String v) {
    int at = -1;
    for (int i = 0; i < v.length(); i++) {
      char c = v.charAt(i);
      if (space(c)) return false;
      if (c == '@') {
        if (at >= 0) return false;
        at = i;
      }
    }
    if (at < 1) return false;
    for (int i = at + 2; i < v.length() - 1; i++) {
      if (v.charAt(i) == '.') return true;
    }
    return false;
  }

  private static boolean phoneChar(char c) {
    return (c >= '0' && c <= '9') || c == ' ' || c == '(' || c == ')' || c == '.' || c == '/' || c == '-';
  }

  /** {@code c} is the ASCII letter {@code lower} in either case (the expression was ASCII case-insensitive). */
  private static boolean letter(String v, int i, char lower) {
    return i < v.length() && (v.charAt(i) == lower || v.charAt(i) == (char) (lower - 32));
  }

  /**
   * An optional "+", at least three of 0-9, space, ( ) . / -, then optionally whitespace, "x", "ext"
   * or "ext.", whitespace and digits. The number takes every such character it can: spaces it takes
   * would otherwise have been the extension's leading whitespace, which may be empty.
   */
  static boolean isPhone(String v) {
    int i = v.startsWith("+") ? 1 : 0;
    int start = i;
    while (i < v.length() && phoneChar(v.charAt(i))) i++;
    if (i - start < 3) return false;
    if (i == v.length()) return true;
    while (i < v.length() && space(v.charAt(i))) i++;
    if (letter(v, i, 'x')) {
      i++;
    } else if (letter(v, i, 'e') && letter(v, i + 1, 'x') && letter(v, i + 2, 't')) {
      i += 3;
      if (i < v.length() && v.charAt(i) == '.') i++;
    } else {
      return false;
    }
    while (i < v.length() && space(v.charAt(i))) i++;
    int digits = i;
    while (i < v.length() && v.charAt(i) >= '0' && v.charAt(i) <= '9') i++;
    return i > digits && i == v.length();
  }

  private static final Pattern NUMBER = Pattern.compile("^-?\\d+(\\.\\d+)?$");
  /** Compiled field patterns by pattern text (a field's pattern is checked against every value written). */
  private static final Map<String, java.util.Optional<SafeRegex>> PATTERNS = new ConcurrentHashMap<>();
  private static final int MAX_PATTERNS = 512;

  /** Trim, drop blanks and duplicates. Accepts a string, a list or null. */
  public static List<String> normalize(Object raw) {
    if (raw == null) return new ArrayList<>();
    java.util.Set<String> out = new java.util.LinkedHashSet<>();
    List<?> list = raw instanceof List<?> l ? l : List.of(raw);
    for (Object v : list) {
      if (v == null) continue;
      String s = String.valueOf(v).trim();
      if (!s.isEmpty()) out.add(s);
    }
    return new ArrayList<>(out);
  }

  public static boolean isWritable(FormDefinition form, FormField field, Mode mode) {
    boolean isRdn = field.attribute().equalsIgnoreCase(form.rdnAttribute());
    return switch (mode) {
      case CREATE -> !field.readOnly() || isRdn;
      case UPDATE -> !field.readOnly();
      case SELF -> !field.readOnly() && field.selfEditable();
    };
  }

  public static String validateField(FormField field, List<String> values, List<OptionItem> resolvedOptions) {
    return validateAgainst(field, values, allowedValues(field, resolvedOptions));
  }

  /**
   * The values a drop-down without custom values accepts, or null when any value is (callers that
   * check many entries against the same field compute it once).
   */
  public static Set<String> allowedValues(FormField field, List<OptionItem> resolvedOptions) {
    if (!field.dropdownWidget() || field.allowsCustomValues()) return null;
    List<OptionItem> options = field.dropdown() instanceof DropdownSource.Static s ? s.options() : resolvedOptions;
    return options == null ? null : options.stream().map(OptionItem::value).collect(Collectors.toSet());
  }

  /** {@link #validateField} with the drop-down's accepted values already worked out ({@link #allowedValues}). */
  public static String validateAgainst(FormField field, List<String> values, Set<String> allowed) {
    String label = field.label();
    if (field.required() && values.isEmpty()) return label + " is required";
    if (!field.multiValued() && values.size() > 1) return label + " accepts a single value";
    for (String v : values) {
      if (field.maxLength() != null && v.length() > field.maxLength()) {
        return label + " must be at most " + field.maxLength() + " characters";
      }
      if (field.dropdownWidget()) {
        if (allowed != null && !allowed.contains(v)) return "\"" + v + "\" is not an allowed value for " + label;
        continue;
      }
      String format = field.format() == null ? "plain" : field.format();
      switch (format) {
        case "email" -> {
          if (!isEmail(v)) return "\"" + v + "\" is not a valid e-mail address";
        }
        case "phone" -> {
          if (!isPhone(v)) return "\"" + v + "\" is not a valid phone number";
        }
        case "number" -> {
          if (!NUMBER.matcher(v).matches()) return "\"" + v + "\" is not a number";
        }
        case "url" -> {
          if (!isUrl(v)) return "\"" + v + "\" is not a valid URL";
        }
        case "dn" -> {
          if (!Dns.isValid(v)) return "\"" + v + "\" is not a valid distinguished name";
        }
        case "date" -> {
          if (Dates.parse(v) == null) return "\"" + v + "\" is not a date (yyyy-mm-dd)";
        }
        default -> {}
      }
      if (field.pattern() != null && !field.pattern().isEmpty()) {
        SafeRegex p;
        try {
          p = fieldPattern(field.pattern()).orElse(null);
        } catch (IllegalArgumentException e) {
          return label + " has an invalid validation pattern";
        }
        try {
          // No pattern: one that is not run (SafeRegex.NotRunException); the field is then not checked against it.
          if (p != null && !p.matches(v)) return "\"" + v + "\" does not match the required format for " + label;
        } catch (SafeRegex.InputTooLongException e) {
          return label + " is too long to check against its required format";
        } catch (SafeRegex.LimitException e) {
          return label + " could not be checked against its required format: " + e.getMessage();
        }
      }
    }
    return null;
  }

  /**
   * A field's pattern, anchored and compiled once. Patterns saved before the checks of
   * {@link SafeRegex#compile} existed still work ({@link SafeRegex#compileStored}), except those
   * no time limit could stop: such a pattern is not run (empty), and the form editor, the log and
   * the startup notices ({@code StoredPatternNotices}) say so.
   */
  private static java.util.Optional<SafeRegex> fieldPattern(String pattern) {
    java.util.Optional<SafeRegex> r = PATTERNS.get(pattern);
    if (r != null) return r;
    try {
      r = java.util.Optional.of(SafeRegex.compileStored(pattern, true, false));
    } catch (SafeRegex.NotRunException e) {
      r = java.util.Optional.empty();
    }
    if (PATTERNS.size() >= MAX_PATTERNS) PATTERNS.clear();
    PATTERNS.put(pattern, r);
    return r;
  }

  private static boolean isUrl(String v) {
    try {
      URI u = new URI(v);
      return u.getScheme() != null && (u.getHost() != null || u.getSchemeSpecificPart() != null);
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * Validate input against the form. Unknown attributes and fields that are not writable in
   * {@code mode} are dropped. Outside CREATE only the attributes present are validated, which
   * allows partial updates. Result keys are lower-cased attribute names.
   */
  public static Result validate(FormDefinition form, Map<String, ?> input, Mode mode, Map<String, List<OptionItem>> resolvedOptions) {
    Map<String, Object> byAttr = new LinkedHashMap<>();
    if (input != null) input.forEach((k, v) -> byAttr.put(k.toLowerCase(Locale.ROOT), v));

    Map<String, List<String>> values = new LinkedHashMap<>();
    Map<String, String> errors = new LinkedHashMap<>();
    for (FormField field : form.fields()) {
      String key = field.attribute().toLowerCase(Locale.ROOT);
      if (!isWritable(form, field, mode)) continue;
      boolean present = byAttr.containsKey(key);
      if (!present && mode != Mode.CREATE) continue;
      List<String> vals = normalize(byAttr.get(key));
      boolean isRdn = key.equalsIgnoreCase(form.rdnAttribute());
      if (isRdn && vals.isEmpty() && (mode == Mode.CREATE || present)) {
        errors.put(key, mode == Mode.CREATE ? field.label() + " is required (it names the entry)" : field.label() + " cannot be empty (it names the entry)");
        continue;
      }
      String err = validateField(field, vals, resolvedOptions == null ? null : resolvedOptions.get(field.id()));
      if (err != null) errors.put(key, err);
      else values.put(key, vals);
    }
    return new Result(values, errors);
  }
}
