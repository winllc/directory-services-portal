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

  /**
   * Java's engine recurses once per repetition of some loops: a long value overflowed the stack, an
   * Error no caller caught. Whether this value overflows depends on the thread's stack (it does with
   * 1 MB, it does not with 4 MB), so the test runs it on a thread with a stack it chose: small enough
   * to overflow whatever -Xss the JVM was started with.
   */
  @Test
  void aPatternTooDeepForTheValueFailsAsALimit() throws Exception {
    SafeRegex re = SafeRegex.compile("(a|a)*b", false, false);
    String value = "a".repeat(SafeRegex.MAX_INPUT_LENGTH);
    java.util.concurrent.atomic.AtomicReference<Throwable> thrown = new java.util.concurrent.atomic.AtomicReference<>();
    Thread small = new Thread(null, () -> {
      try {
        re.extract(value);
      } catch (Throwable t) {
        thrown.set(t);
      }
    }, "small-stack", 256 * 1024);
    small.start();
    small.join(10_000);
    assertThat(small.isAlive()).as("the match ended").isFalse();
    assertThat(thrown.get()).isInstanceOf(SafeRegex.TooComplexException.class).isInstanceOf(SafeRegex.LimitException.class)
        .hasMessageContaining("too complex");
    // On this thread, whatever its stack: the value is answered or refused as a limit, never an Error.
    try {
      assertThat(re.extract(value)).isNull();
    } catch (SafeRegex.LimitException expected) {
      // A stack too small for it, or the time budget spent.
    }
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

  /** P2-SEC-01, as reproduced: thirty negative lookbehinds nested in one another, 421 characters. */
  static String nestedLookbehinds(int depth, int width) {
    String p = "(?<!\\zb{0," + width + "})";
    for (int k = 1; k < depth; k++) p = "(?<!" + p + "\\zb{0," + width + "})";
    return p;
  }

  /**
   * P2-SEC-01: a lookbehind tries every place it could start at, and reads nothing at any of them when
   * its body fails on an assertion; one inside another multiplies the two loops. Neither the match
   * budget nor a chart's budget stopped it: ten characters took 10.6 s, twelve more than a minute.
   */
  @Test
  void lookbehindsThatLoopWithoutReadingAreRefused() {
    String reproduced = nestedLookbehinds(30, 30) + "b";
    assertThat(reproduced).hasSize(421);
    refused(reproduced, "inside another lookaround");
    refused(".*(?<!(?<!(?<!\\zb{0,1000})\\zb{0,1000})\\zb{0,1000})", "may differ by at most 31 characters");
    refused(".*(?<!(?<!(?<!\\zb{0,3})\\zb{0,3})\\zb{0,3})", "inside another lookaround");
    refused("(?<=(?<=a)b)c", "inside another lookaround");
    refused("(?<!(?<!a))", "inside another lookaround");
    // Through a lookahead, a group or a repeat too.
    refused("(?=(?<=a)b)b", "inside another lookaround");
    refused("(?<=a(?=b(?<!c)))", "inside another lookaround");
    refused("(?!(?:x|(?:(?<=a)b){2}))", "inside another lookaround");
    // Not nested: one loop of 1,001 places a position; 29 of them took 393 ms on 4,096 characters.
    refused("(?<!\\zb{0,1000})b", "may differ by at most 31 characters");
    refused("(?<=a{1,33})b", "matches 1 to 33");
    refused("(?<=(?:ab|c{40})?)d", "matches 0 to 40");
    // Java 21 accepts a lookbehind without a longest length, and then tries every earlier position.
    refused("(?<=a+)b", "needs a longest length");
    refused("(?<=a*)b", "needs a longest length");
    refused("(?<!\\w{2,})b", "needs a longest length");
    refused("(?<=\\X)b", "needs a longest length");
    // Each within the limit, too many places together (3 x 32).
    refused("(?<!\\zb{0,31})(?<!\\zc{0,31})(?<!\\zd{0,31})b", "too many lengths to try between them");
    refused("(?<=a{0,20})".repeat(4) + "b", "too many lengths to try between them");
  }

  /** P2-SEC-01: lookbehinds of a fixed or nearly fixed length are what validation patterns use, and stay accepted. */
  @Test
  void ordinaryLookbehindsAreAccepted() {
    for (String p : List.of("(?<!\\.)[a-z]+", "(?<=\\d{3})-", "(?<=^|,)\\w+", "(?<!https?://)www", "(?<=\\R)x", "(?<![A-Za-z0-9])\\d{4}(?![A-Za-z0-9])",
        "(?<=a(?=b))b", "(?<=\\$)\\d+(?<!00)", "(?<=[A-Z]{2,5}-)\\d+", "(?:(?<=a)b)+", "(?<!\\zb{0,31})(?<!\\zc{0,31})b", "(?<=😀)x",
        "(?<=a{1,3})b", "(?<!x)y", "(?<=(?:ab){0,10})d", "(?<=(?:ab|c)?)d")) {
      SafeRegex re = SafeRegex.compile(p, false, false);
      assertThat(re.pattern()).as(p).isNotEmpty();
    }
    assertThat(SafeRegex.compile("(?<=\\d{3})-(\\d+)", false, false).extract("555-1234")).isEqualTo("1234");
    assertThat(SafeRegex.compile("(?<!\\.)[a-z]+", true, false).matches("abc")).isTrue();
    assertThat(RegexCheck.width(RegexCheckAccess.parse("(?:ab|c{2,5})?\\R\\d"))).containsExactly(2, 8);
  }

  /**
   * P2-SEC-01: what the accepted lookbehinds can still cost. The most places the rules allow (64),
   * behind the most ways of matching nothing (16), on the longest value (4,096 characters), where
   * nothing is read at all: bounded by the value's length, a few times the match budget at most.
   */
  @Test
  void theMostLookbehindWorkAcceptedStaysBounded() {
    String worst = "(?:|)(?:|)(?:|)(?:|)(?<!\\zb{0,31})(?<!\\zc{0,31})(?!)";
    List<String> patterns = List.of(worst, "(?<!\\zb{0,31})(?<!\\zc{0,31})b", "(?:(?<!\\zb{0,31})a|(?<!\\zc{0,31})a)*b",
        "(?:(?<=a{0,31})a){1000}(?<!\\zc{0,31})z");
    String value = "a".repeat(SafeRegex.MAX_INPUT_LENGTH);
    for (String p : patterns) {
      SafeRegex found = SafeRegex.compile(p, false, false);
      SafeRegex whole = SafeRegex.compile(p, true, false);
      long[] nanos = new long[1];
      assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
        long start = System.nanoTime();
        try {
          found.extract(value);
          whole.matches(value);
        } catch (SafeRegex.LimitException expected) {
          // Stopped by the budget: it ended.
        }
        nanos[0] = System.nanoTime() - start;
      }, p);
      System.out.printf("SafeRegexTest: %s on %d characters: %d ms%n", p, value.length(), nanos[0] / 1_000_000);
    }
  }

  /**
   * P2-SEC-08: the test for "a stored pattern the checks can't read has a lookbehind" overlooked
   * one behind a comment that the UNIX_LINES flag carries past a line separator, so that pattern
   * was run as written. Whatever stands between {@code ?<} and the {@code =}: when Java reads a
   * lookbehind, the pattern is not run.
   */
  @Test
  void aLookbehindBehindWhiteSpaceAndCommentsIsFoundAsJavaReadsIt() {
    for (String p : List.of("(?xd)(?<#c\u2028\n=a)b", "(?xd)(?<#c\r\n=a)b", "(?xd)(?<#\u0085#\u2029\n \t!a)b", "(?x)(?<#c\r=a)b",
        "(?x)(?<#c\r\n#\n=a)b", "(?x)(?< # c\n =a)b", "(?x)(?<\u000B\f#\n#\n=a)b")) {
      assertThat(Pattern.compile(p).matcher("ab").find()).as(p).isEqualTo(p.contains("=a"));
      assertThat(SafeRegex.storedProblem(p)).as(p).contains("has a lookbehind and can't be checked");
      assertThatThrownBy(() -> SafeRegex.compileStored(p, false, false)).as(p).isInstanceOf(SafeRegex.NotRunException.class);
    }
    // Every filling of up to five characters, in both line modes: Java's own reading decides.
    char[] fill = {' ', '\t', '\n', '\r', '\u000B', '\u0085', '\u2028', '#', 'c', '='};
    int lookbehinds = 0;
    for (String flags : List.of("(?x)", "(?xd)", "(?dx)")) {
      for (int length = 0; length <= 5; length++) {
        int[] at = new int[length];
        do {
          StringBuilder between = new StringBuilder();
          for (int i : at) between.append(fill[i]);
          String p = flags + "(?<" + between + "=a)b";
          boolean lookbehind;
          try {
            Pattern java = Pattern.compile(p);
            lookbehind = java.matcher("ab").find() && !java.matcher("b").find();
          } catch (java.util.regex.PatternSyntaxException invalid) {
            lookbehind = false;
          }
          if (lookbehind) {
            lookbehinds++;
            if (SafeRegex.storedProblem(p) == null) throw new AssertionError("Overlooked: " + p.replace("\n", "\\n").replace("\r", "\\r"));
          }
        } while (nextFilling(at, fill.length));
      }
    }
    assertThat(lookbehinds).isGreaterThan(1_000);
    // Without a lookbehind, as before: used as written.
    for (String p : List.of("(?x) a?<b # =c", "(?x)(?<n> # =\n a)", "a?<b")) {
      assertThat(SafeRegex.storedProblem(p)).as(p).isNull();
    }
    // More is taken for a lookbehind, never less: the text of a comment counts too.
    assertThat(SafeRegex.storedProblem("(?x)a # ?<=\n")).contains("can't be checked");
  }

  private static boolean nextFilling(int[] at, int base) {
    for (int i = at.length - 1; i >= 0; i--) {
      if (++at[i] < base) return true;
      at[i] = 0;
    }
    return false;
  }

  /**
   * P2-SEC-08: on a long stored pattern the same test took minutes (a run of {@code #} after
   * {@code ?<}: 133 s for 100,000 of them) or ended in a StackOverflowError (2,000 short comments).
   */
  @Test
  void aLongStoredPatternIsReadForALookbehindInLinearTime() {
    List<String> long_ = List.of("a?<" + "#".repeat(100_000), "(?x)a?<" + "#\n".repeat(50_000), "a" + "?<#".repeat(40_000),
        "(?x)a?<" + " #\r".repeat(40_000) + "b");
    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
      for (String p : long_) assertThat(SafeRegex.storedProblem(p)).isNull();
      assertThat(SafeRegex.hasLookbehind("(?<" + " #\n".repeat(40_000) + "=a)b")).isTrue();
      assertThat(SafeRegex.hasLookbehind("(?<" + " #\n".repeat(40_000) + "a)b")).isFalse();
    });
  }

  /**
   * P2-SEC-01: a stored pattern the checks refuse was run as written. One whose lookbehind no budget
   * stops is not run at all, and neither is one the checks can't read that has a lookbehind.
   */
  @Test
  void storedPatternsNoBudgetStopsAreNotRun() {
    String reproduced = nestedLookbehinds(30, 30) + "b";
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
      assertThatThrownBy(() -> SafeRegex.compileStored(reproduced, true, false)).isInstanceOf(SafeRegex.NotRunException.class)
          .hasMessageContaining("inside another lookaround");
    });
    assertThat(SafeRegex.storedProblem(reproduced)).contains("inside another lookaround");
    assertThat(SafeRegex.storedProblem("(?<=a+)b")).contains("needs a longest length");
    // The checks don't read back-references or the comments flag: with a lookbehind, such a pattern can't be told from a hostile one.
    for (String p : List.of("(a)\\1" + nestedLookbehinds(30, 30), "(?x) (?< ! (?< ! \\z b{0,30} ) \\z b{0,30} ) b", "(?x)(?<#c\n!(?<=a+)b)c", "(a)\\1(?<!x)")) {
      assertThatThrownBy(() -> SafeRegex.compileStored(p, false, false)).as(p).isInstanceOf(SafeRegex.NotRunException.class)
          .hasMessageContaining("has a lookbehind and can't be checked");
      assertThat(SafeRegex.storedProblem(p)).as(p).contains("can't be checked");
    }
    // Without a lookbehind, as before: used as written, with the budget.
    for (String p : List.of("(\\w*)+", "(a)\\1", "(?x) a b", "(?<n>a)\\k<n>", "[a-z&&[^b]]+")) {
      assertThat(SafeRegex.storedProblem(p)).as(p).isNull();
      assertThat(SafeRegex.compileStored(p, false, false).pattern()).as(p).isEqualTo(p);
    }
    // One Java can't compile is an invalid pattern, as before, with or without a lookbehind.
    for (String p : List.of("(", "(?<=a(", "(?<!a)[")) {
      assertThatThrownBy(() -> SafeRegex.compileStored(p, false, false)).as(p).isNotInstanceOf(SafeRegex.NotRunException.class)
          .hasMessageContaining("Invalid pattern");
      assertThat(SafeRegex.storedProblem(p)).as(p).isNull();
    }
    assertThat(SafeRegex.storedProblem("[A-Z]{2}\\d{4}")).isNull();
    assertThat(SafeRegex.storedProblem("(?<!\\.)[a-z]+")).isNull();
    assertThat(SafeRegex.storedProblem(null)).isNull();
  }

  private static void refused(String pattern, String message) {
    assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
      assertThatThrownBy(() -> SafeRegex.compile(pattern, false, false)).as(pattern)
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    });
  }
}
