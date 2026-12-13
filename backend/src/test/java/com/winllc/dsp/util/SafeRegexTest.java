package com.winllc.dsp.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** MET-01, MET-02, ENT-07: user-supplied patterns can't run without bound. */
class SafeRegexTest {

  /** Patterns the engine loops or backtracks on without reading input: no time budget could stop them. */
  @Test
  void patternsThatRunWithoutReadingAreRefused() {
    // MET-01, as reproduced: pinned a metrics thread at 100% CPU until restart.
    refused("(?:(?:\\z){2147483647}){2147483647}", "Repetition counts above 1000");
    refused("a{1001}", "Repetition counts above 1000");
    refused("a{0000002147483647}", "Repetition counts above 1000");
    // Small counts, nested: a million empty iterations per level.
    refused("(?:(?:\\z){1000}){1000}", "can match nothing");
    // Matches nothing in the middle of a value, where "" alone would not show it.
    refused("(?:(?<!^)){1000}", "can match nothing");
    refused("(\\w*)+", "can match nothing");
    refused("(?:a|b?)+$", "can match nothing");
    refused("(?:a?){2,5}", "can match nothing");
    refused("^*", "can match nothing");
    refused("(?=a)+", "can match nothing");
    // No repetition at all: 2^28 ways of matching nothing, explored one by one.
    refused("(?:\\z|\\z)".repeat(28) + "(?!)", "too many ways of matching nothing");
    refused("(?:(?!$)|(?!$))".repeat(26) + "(?!)", "too many ways of matching nothing");
    refused("(?:$)?".repeat(5) + "x", "too many ways of matching nothing");
  }

  @Test
  void unsupportedConstructsAreRefusedWithAReason() {
    refused("(a)\\1", "Back-references");
    refused("(?<n>a)\\k<n>", "Back-references");
    refused("(?x) a b", "comments");
    refused("(?i-x:a)", "comments");
    refused("[a[b]]", "Write \\[");
    refused("[a&&b]", "intersection");
    refused("a{2}{3}", "repeated twice");
    refused("a**", "Invalid pattern");
    refused("{1}", "Nothing to repeat");
    // Java refuses these too, with its own message.
    refused("a{", "Invalid pattern");
    refused("x{,3}", "Invalid pattern");
    refused("x{3,2}", "Invalid pattern");
    refused("\\N{LATIN SMALL LETTER A}", "\\N");
    refused("\\b{g}", "\\b{");
    refused("(", "Invalid pattern");
    refused("[z-a]", "Invalid pattern");
    refused("\\p{NoSuchProperty}", "Invalid pattern");
    refused("(?<n>a)(?<n>b)", "Invalid pattern");
    refused("", "empty");
    refused("a".repeat(SafeRegex.MAX_PATTERN_LENGTH + 1), "too long");
  }

  /** Classic catastrophic backtracking reads input all along: the budget stops it within the match budget. */
  @Test
  void backtrackingPatternsStayWithinTheBudget() {
    List<String> patterns = List.of("(a+)+$", "(a|a)*b", "(.*a){12}x", "(\\w+\\s?)*$", "^(\\d+)*$", "(x+x+)+y",
        "(?:a{1000}){1000}b", "(?:(?:a|aa)+)+c", "^(([a-z])+.)+[A-Z]([a-z])+$");
    List<String> inputs = List.of("a".repeat(40) + "!", "a".repeat(4000) + "!", "1".repeat(60) + "x", "x".repeat(60),
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "a a a a a a a a a a a a a a a a a a a a a a a a a!");
    for (String p : patterns) {
      SafeRegex re = SafeRegex.compile(p, false, false);
      SafeRegex anchored = SafeRegex.compile(p, true, true);
      for (String in : inputs) {
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
          try {
            re.extract(in);
            anchored.matches(in);
          } catch (SafeRegex.TimeoutException | SafeRegex.TooComplexException expected) {
            // Stopped by the budget, or too deep for the stack: either way it ends, at once.
          }
        }, p + " on " + in.length() + " characters");
      }
    }
  }

  /** The canonical form that is compiled matches exactly what the pattern as written matches. */
  @Test
  void acceptedPatternsMatchAsJavaWouldMatchThem() {
    List<String> patterns = List.of(
        "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$", "^([A-Za-z]+)", "@(.+)$", "^\\+?[0-9 ()./-]{3,}(\\s*(x|ext\\.?)\\s*\\d+)?$",
        "[\\w.-]+@[\\w-]+(\\.[\\w-]+)+", "^[A-Z]{2}\\d{6}$", "(?i)^cn=([^,]+)", "\\p{L}+", "\\pL+\\PL", "[^,]+",
        "(\\d{3})-(\\d{4})", "[\\]\\[]", "[]a]+", "[^]a]", "[\\w-.]+", "[a-c-e]+", "[-a]", "[a-]", "[--/]", "[\\d-z]+",
        "\\Qa.b\\E+", "\\x{41}\\x42\\u0043", "\\0101\\0477", "\\t\\n\\cA", "(?<year>\\d{4})-(?<month>\\d{2})",
        "(?=.*\\d)(?=.*[a-z]).{8,}", "(?<!x)y", "(?<=a{1,3})b", "\\R", "\\b\\w+\\b", "(?>a+)b", "a++b", "x*?y", "a{3}+",
        "a{2,}?", "(?:ab|cd){1,3}", "a|b|", "^$", "(?s)a.b", "(?m)^b$", "(?i:É)x", "(?U)\\w+", "\\h+\\v?", "[\\p{Lu}\\d]+",
        "\\.\\*\\+\\?\\(\\)\\{\\}\\|\\^\\$\\/", "a]b}", "^(?:\\+?1[-. ]?)?\\(?\\d{3}\\)?[-. ]?\\d{3}[-. ]?\\d{4}$",
        "(?:^|,)(\\w+)(?:$|,)", "\\Gx", "\\Aa\\z", "a\\Z", "😀+", "\\x{1F600}", "\\uD83D\\uDE00", "[😀-😂]");
    List<String> inputs = List.of("", "a", "abc", "Alice", "alice@example.com", "a.b+c@sub.example.org", "+1 (555) 123-4567 ext 9",
        "AB123456", "cn=Bob,ou=People", "Ünïcödé text", "x,y", "555-1234", "][", "]]a", "b", "foo-bar.baz", "abcde-",
        "-", "a.ba.b", "\t\n\u0001", "2026-12", "passw0rdx", "xy", "aaab", "aaa", "\r\n", "the word", "xxxy", "abcdab",
        "a\nb", "éx", "ÉX", "a]b}", ".*+?(){}|^$/", "555 123 4567", ",one,", "xx", "a", "a\n", "😀😀", "😁", "A", "AB", "ABC", "A'7");
    for (String p : patterns) {
      for (boolean ignoreCase : new boolean[] {false, true}) {
        int flags = ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
        Pattern plain = Pattern.compile(p, flags);
        Pattern whole = Pattern.compile("^(?:" + p + ")$", flags);
        SafeRegex found = SafeRegex.compile(p, false, ignoreCase);
        SafeRegex matched = SafeRegex.compile(p, true, ignoreCase);
        for (String in : inputs) {
          Matcher m = plain.matcher(in);
          String expected = m.find() ? (m.groupCount() >= 1 ? m.group(1) : m.group()) : null;
          assertThat(found.extract(in)).as("%s on \"%s\" (canonical %s)", p, in, found.pattern()).isEqualTo(expected);
          assertThat(matched.matches(in)).as("anchored %s on \"%s\"", p, in).isEqualTo(whole.matcher(in).matches());
        }
      }
    }
  }

  /** Java's engine recurses once per repetition of some loops: a long value overflowed the stack, an Error no caller caught. */
  @Test
  void aPatternTooDeepForTheValueFailsAsALimit() {
    SafeRegex re = SafeRegex.compile("(a|a)*b", false, false);
    assertThatThrownBy(() -> re.extract("a".repeat(SafeRegex.MAX_INPUT_LENGTH))).isInstanceOf(SafeRegex.TooComplexException.class)
        .isInstanceOf(SafeRegex.LimitException.class).hasMessageContaining("too complex");
    assertThat(re.extract("aab")).isEqualTo("a");
  }

  @Test
  void longInputsAndSpentBudgetsAreRefused() {
    SafeRegex re = SafeRegex.compile("a+", false, false);
    assertThat(re.extract("a".repeat(SafeRegex.MAX_INPUT_LENGTH))).hasSize(SafeRegex.MAX_INPUT_LENGTH);
    assertThatThrownBy(() -> re.extract("a".repeat(SafeRegex.MAX_INPUT_LENGTH + 1))).isInstanceOf(SafeRegex.InputTooLongException.class);
    assertThatThrownBy(() -> re.extract("aaa", 0)).isInstanceOf(SafeRegex.TimeoutException.class);
  }

  /** Form field patterns saved before these checks keep working, still with the budget (ENT-07). */
  @Test
  void storedPatternsTheChecksRefuseStillWork() {
    SafeRegex legacy = SafeRegex.compileStored("(\\w*)+", true, false);
    assertThat(legacy.matches("abc")).isTrue();
    assertThat(legacy.matches("a-b")).isFalse();
    assertThat(SafeRegex.compileStored("(a)\\1", true, false).matches("aa")).isTrue();
    assertThat(SafeRegex.compileStored("[a-z]+", true, false).pattern()).isEqualTo("^(?:[a-z]+)$");
    assertThatThrownBy(() -> SafeRegex.compileStored("(", true, false)).hasMessageContaining("Invalid pattern");
    assertThatThrownBy(() -> legacy.matches("a".repeat(SafeRegex.MAX_INPUT_LENGTH + 1))).isInstanceOf(SafeRegex.InputTooLongException.class);
  }

  private static void refused(String pattern, String message) {
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
      assertThatThrownBy(() -> SafeRegex.compile(pattern, false, false)).as(pattern)
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    });
  }
}
