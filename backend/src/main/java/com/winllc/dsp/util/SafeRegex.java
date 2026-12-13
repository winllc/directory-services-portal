package com.winllc.dsp.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Regular expressions supplied by users (metric transforms, analysis rules, form field patterns),
 * evaluated with a time budget per match so a catastrophically backtracking pattern can't tie up
 * a thread.
 *
 * <p>The budget is enforced as the engine reads characters, so {@link #compile} first refuses the
 * patterns the engine can run on without reading any ({@link RegexCheck}), and compiles the checked,
 * canonical form. Inputs longer than {@value #MAX_INPUT_LENGTH} characters are not matched
 * ({@link InputTooLongException}).
 */
public final class SafeRegex {
  private static final Logger log = LoggerFactory.getLogger(SafeRegex.class);
  public static final int MAX_PATTERN_LENGTH = 500;
  /** Longest input a pattern is matched against. */
  public static final int MAX_INPUT_LENGTH = 4096;
  /** Time budget of one match. */
  public static final long MATCH_BUDGET_NANOS = 50_000_000L;
  /** Stored patterns already reported as compiled without the checks (logged once each). */
  private static final Map<String, Boolean> UNCHECKED = new ConcurrentHashMap<>();

  /** A limit reached while matching: the input or the time. */
  public abstract static sealed class LimitException extends RuntimeException
      permits TimeoutException, InputTooLongException, TooComplexException {
    LimitException(String message) {
      super(message, null, false, false);
    }
  }

  /** Thrown when a match (or the caller's budget for several) runs out of time. */
  public static final class TimeoutException extends LimitException {
    TimeoutException() {
      this("The regular expression took too long to evaluate");
    }

    public TimeoutException(String message) {
      super(message);
    }
  }

  /** Thrown for an input longer than {@link #MAX_INPUT_LENGTH}. */
  public static final class InputTooLongException extends LimitException {
    InputTooLongException() {
      super("The value is too long to match against a pattern (more than " + MAX_INPUT_LENGTH + " characters)");
    }
  }

  /**
   * Thrown when the engine runs out of stack on a value: it recurses once per repetition of some
   * loops (alternations, groups), so a long value can overflow it, an Error no caller expects.
   */
  public static final class TooComplexException extends LimitException {
    TooComplexException() {
      super("The regular expression is too complex for a value this long");
    }
  }

  private final Pattern pattern;

  private SafeRegex(Pattern pattern) {
    this.pattern = pattern;
  }

  /**
   * Checks and compiles a pattern a user supplies now, or throws IllegalArgumentException with a
   * readable message (also for patterns the checks refuse, see {@link RegexCheck}).
   */
  public static SafeRegex compile(String regex, boolean anchored, boolean ignoreCase) {
    if (regex == null || regex.isEmpty()) throw new IllegalArgumentException("The pattern is empty");
    if (regex.length() > MAX_PATTERN_LENGTH) throw new IllegalArgumentException("The pattern is too long");
    String canonical;
    try {
      canonical = RegexCheck.canonical(regex);
    } catch (IllegalArgumentException e) {
      // Java's own message when it can't compile the pattern either (e.g. an unclosed group).
      try {
        Pattern.compile(regex);
      } catch (PatternSyntaxException syntax) {
        throw new IllegalArgumentException("Invalid pattern: " + syntax.getDescription());
      }
      throw e;
    }
    return build(canonical, anchored, ignoreCase);
  }

  /**
   * A pattern stored before {@link #compile}'s checks existed (an administrator's form field
   * pattern): checked like {@link #compile} when it passes; otherwise compiled as written, still
   * with the time budget and the input limit, and logged once. Throws IllegalArgumentException
   * only when Java can't compile it.
   */
  public static SafeRegex compileStored(String regex, boolean anchored, boolean ignoreCase) {
    try {
      return compile(regex, anchored, ignoreCase);
    } catch (IllegalArgumentException refused) {
      SafeRegex r = build(regex, anchored, ignoreCase);
      if (UNCHECKED.size() < 1_000 && UNCHECKED.putIfAbsent(regex, Boolean.TRUE) == null) {
        log.warn("A stored pattern can't be checked for unbounded matching ({}); it is used as written: {}",
            LogSafe.of(refused.getMessage()), LogSafe.of(regex));
      }
      return r;
    }
  }

  private static SafeRegex build(String source, boolean anchored, boolean ignoreCase) {
    try {
      String s = anchored ? "^(?:" + source + ")$" : source;
      return new SafeRegex(Pattern.compile(s, ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0));
    } catch (PatternSyntaxException e) {
      throw new IllegalArgumentException("Invalid pattern: " + e.getDescription());
    }
  }

  /** The compiled (canonical) pattern. */
  public String pattern() {
    return pattern.pattern();
  }

  public boolean matches(String input) {
    Matcher m = matcher(input, MATCH_BUDGET_NANOS);
    try {
      return m.matches();
    } catch (StackOverflowError e) {
      throw new TooComplexException();
    }
  }

  /** The first capture group of the first match (or the whole match without groups); null when nothing matches. */
  public String extract(String input) {
    return extract(input, MATCH_BUDGET_NANOS);
  }

  /** {@link #extract(String)} with at most {@code budgetNanos} (and at most the budget of one match). */
  public String extract(String input, long budgetNanos) {
    Matcher m = matcher(input, budgetNanos);
    try {
      if (!m.find()) return null;
    } catch (StackOverflowError e) {
      throw new TooComplexException();
    }
    return m.groupCount() >= 1 ? m.group(1) : m.group();
  }

  private Matcher matcher(String input, long budgetNanos) {
    if (input.length() > MAX_INPUT_LENGTH) throw new InputTooLongException();
    long budget = Math.min(budgetNanos, MATCH_BUDGET_NANOS);
    if (budget <= 0) throw new TimeoutException();
    return pattern.matcher(new Deadline(input, System.nanoTime() + budget));
  }

  /** A CharSequence that fails once its deadline passes; the regex engine reads every character through it. */
  private static final class Deadline implements CharSequence {
    private final CharSequence inner;
    private final long deadline;
    private int reads;

    Deadline(CharSequence inner, long deadline) {
      this.inner = inner;
      this.deadline = deadline;
    }

    @Override
    public char charAt(int index) {
      // Backtracking re-reads the same few characters, so count reads rather than positions.
      if ((++reads & 0xff) == 0 && System.nanoTime() > deadline) throw new TimeoutException();
      return inner.charAt(index);
    }

    @Override
    public int length() {
      return inner.length();
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      return new Deadline(inner.subSequence(start, end), deadline);
    }

    @Override
    public String toString() {
      return inner.toString();
    }
  }
}
