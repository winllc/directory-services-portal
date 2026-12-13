package com.winllc.dsp.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.winllc.dsp.model.FormField;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The e-mail and phone formats are checked by a scan, not by their regular expressions, which took
 * time quadratic in a long value's length: 5.8 s of CPU for one 40,000-character e-mail value,
 * 10.5 s for a phone value of a digit and 40,000 spaces. The scans accept exactly what the
 * expressions accepted, which are kept here to compare against.
 */
class FormatChecksTest {
  /** The expressions the formats were checked with before, as the reference. */
  static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
  static final Pattern PHONE = Pattern.compile("^\\+?[0-9 ()./-]{3,}(\\s*(x|ext\\.?)\\s*\\d+)?$", Pattern.CASE_INSENSITIVE);

  static FormField field(String format) {
    return new FormField("f", "description", "Value", null, "text", false, false, false, false, format, null, null, null, null,
        null, null, null);
  }

  static boolean accepted(String format, String value) {
    return FormValidator.validateField(field(format), List.of(value), null) == null;
  }

  /** Characters that steer both checks: separators, letters of "ext", Java's \s and look-alikes. */
  static final String ALPHABET = "0123456789 ()./-+@.xXeEtTa\t\n\u000B\f\r  \u0085ſ";
  /** Pieces that make accepted values likely, so both answers are compared often. */
  static final String[] PIECES = {"a", "b", "@", ".", "1", "23", "456", " ", "  ", "+", "(", ")", "-", "/", "x", "X", "ext", "EXT.",
      "Ext", "\t", "\n", "\u000B", " ", "e", "t"};

  static final String[] EXTENSIONS = {"x", "X", "ext", "EXT.", "Ext", "ex", "ext.."};
  static final String SPACES = " \t\n\u000B\f\r";

  static String chars(Random r, String from, int max) {
    StringBuilder b = new StringBuilder();
    for (int n = r.nextInt(max + 1); n > 0; n--) b.append(from.charAt(r.nextInt(from.length())));
    return b.toString();
  }

  static String random(Random r) {
    StringBuilder b = new StringBuilder();
    switch (r.nextInt(4)) {
      case 0 -> b.append(chars(r, ALPHABET, 12));
      case 1 -> {
        for (int n = r.nextInt(7); n > 0; n--) b.append(PIECES[r.nextInt(PIECES.length)]);
      }
      // Shaped like an address: local@domain.part, each part possibly empty.
      case 2 -> b.append(chars(r, "ab.", 3)).append('@').append(chars(r, "ab.", 3)).append('.').append(chars(r, "ab.", 3));
      // Shaped like a phone number, possibly with an extension.
      default -> {
        if (r.nextBoolean()) b.append('+');
        b.append(chars(r, "0123456789 ()./-", 6));
        if (r.nextBoolean()) {
          b.append(chars(r, SPACES, 2)).append(EXTENSIONS[r.nextInt(EXTENSIONS.length)]).append(chars(r, SPACES, 2))
              .append(chars(r, "0123456789", 3));
        }
      }
    }
    // Sometimes one character changed to any of the alphabet's.
    if (b.length() > 0 && r.nextInt(3) == 0) b.setCharAt(r.nextInt(b.length()), ALPHABET.charAt(r.nextInt(ALPHABET.length())));
    return b.toString();
  }

  @Test
  void theChecksAcceptExactlyWhatTheExpressionsAccepted() {
    Random r = new Random(20261213);
    List<String> differ = new ArrayList<>();
    int emails = 0;
    int phones = 0;
    for (int i = 0; i < 300_000; i++) {
      String v = random(r);
      boolean email = EMAIL.matcher(v).matches();
      boolean phone = PHONE.matcher(v).matches();
      if (accepted("email", v) != email) differ.add("email " + v.replace("\n", "\\n") + " -> " + !email);
      if (accepted("phone", v) != phone) differ.add("phone " + v.replace("\n", "\\n") + " -> " + !phone);
      if (email) emails++;
      if (phone) phones++;
    }
    assertThat(differ).isEmpty();
    // Both answers came up often enough for the comparison to mean something.
    assertThat(emails).isGreaterThan(1_000);
    assertThat(phones).isGreaterThan(1_000);
  }

  @Test
  void edgeCases() {
    assertThat(accepted("email", "a@.b.c")).isTrue();
    assertThat(accepted("email", "a@b..c")).isTrue();
    assertThat(accepted("email", "a@.b")).isFalse();
    assertThat(accepted("email", "a@b.")).isFalse();
    assertThat(accepted("email", "a@b.c\n")).isFalse();
    assertThat(accepted("email", "a@b.c ")).isTrue(); // not Java's \s
    assertThat(accepted("phone", "123x9")).isTrue();
    assertThat(accepted("phone", "123\tEXT.\t9")).isTrue();
    assertThat(accepted("phone", "+1 2")).isTrue();
    assertThat(accepted("phone", "+12")).isFalse();
    assertThat(accepted("phone", "12 x")).isFalse();
    assertThat(accepted("phone", "123 ext")).isFalse();
    assertThat(accepted("phone", "123 ſx1")).isFalse(); // not ASCII
  }

  @Test
  void aLongValueTakesLinearTime() {
    String spaces = " ".repeat(50_000);
    List<String> values = List.of("a@" + ".".repeat(50_000) + "@", "a@b" + " ".repeat(50_000) + " ");
    List<String> phones = List.of("1" + spaces + "!", "1" + spaces + "x!", "+" + "1".repeat(50_000) + "x" + spaces + "a");
    long started = System.nanoTime();
    for (String v : values) assertThat(accepted("email", v)).isFalse();
    for (String v : phones) assertThat(accepted("phone", v)).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
  }
}
