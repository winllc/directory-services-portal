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
 * ({@link InputTooLongException}). A stored pattern is run as written when it only fails those
 * checks for a form they don't read, but never when a lookbehind makes it one no budget stops
 * ({@link NotRunException}).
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

  /**
   * A stored pattern that is not run at all: a lookbehind in it loops without reading, so neither
   * the time budget nor the input limit bounds a match.
   */
  public static final class NotRunException extends IllegalArgumentException {
    NotRunException(String message) {
      super(message);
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
   * when Java can't compile it, and {@link NotRunException} when it must not be run
   * ({@link #storedProblem}).
   */
  public static SafeRegex compileStored(String regex, boolean anchored, boolean ignoreCase) {
    try {
      return compile(regex, anchored, ignoreCase);
    } catch (IllegalArgumentException refused) {
      // Throws when Java can't compile it either: an invalid pattern, as before.
      SafeRegex r = refused instanceof RegexCheck.Unstoppable ? null : build(regex, anchored, ignoreCase);
      String problem = notRun(regex, refused);
      boolean first = UNCHECKED.size() < 1_000 && UNCHECKED.putIfAbsent(regex, Boolean.TRUE) == null;
      if (problem != null) {
        if (first) log.warn("A stored pattern is NOT USED, no time limit could stop it ({}): {}", LogSafe.of(problem), LogSafe.of(regex));
        throw new NotRunException(problem);
      }
      if (first) {
        log.warn("A stored pattern can't be checked for unbounded matching ({}); it is used as written: {}",
            LogSafe.of(refused.getMessage()), LogSafe.of(regex));
      }
      return r;
    }
  }

  /**
   * Why a stored pattern is not run ({@link #compileStored} throws {@link NotRunException}), or
   * null when it is run, or is one Java can't compile: one of its lookbehinds is of a form the
   * checks refuse, or the checks can't read the pattern and it has a lookbehind, which then can't
   * be told from such a one.
   */
  public static String storedProblem(String regex) {
    if (regex == null || regex.isEmpty()) return null;
    try {
      compile(regex, false, false);
      return null;
    } catch (IllegalArgumentException refused) {
      if (!(refused instanceof RegexCheck.Unstoppable)) {
        try {
          Pattern.compile(regex);
        } catch (PatternSyntaxException invalid) {
          return null;
        }
      }
      return notRun(regex, refused);
    }
  }

  private static String notRun(String regex, IllegalArgumentException refused) {
    if (refused instanceof RegexCheck.Unstoppable) return refused.getMessage();
    if (hasLookbehind(regex)) return "it has a lookbehind and can't be checked (" + refused.getMessage() + ")";
    return null;
  }

  /**
   * Whether the pattern has a lookbehind as Java may read one: {@code ?<} and then {@code =} or
   * {@code !}, with the comments flag also after white space and comments. A comment ends at any
   * line terminator, or with the UNIX_LINES flag only at a line feed; which of the two holds at a
   * place can't be told without reading the pattern as Java does, so both readings count, and so
   * does white space without the comments flag (more is taken for a lookbehind, never less).
   *
   * <p>One pass from the end, in a time that grows with the length. The regular expression that
   * was here took minutes on a stored pattern with a long run of {@code #} after {@code ?<}, ended
   * in a StackOverflowError on a long run of short comments, and overlooked a lookbehind behind a
   * comment that only UNIX_LINES carries past a line separator (P2-SEC-08).
   */
  static boolean hasLookbehind(String regex) {
    return hasLookbehind(regex, false) || hasLookbehind(regex, true);
  }

  private static boolean hasLookbehind(String s, boolean unixLines) {
    // For a place: read from it past white space and comments, the next character is = or !.
    boolean next = false; // the place after this one
    boolean next2 = false; // the place after that
    boolean lineEnd = false; // the next line terminator, where a comment that starts here ends
    for (int i = s.length() - 1; i >= 0; i--) {
      char c = s.charAt(i);
      if (c == '?' && next2 && s.charAt(i + 1) == '<') return true;
      boolean here;
      if (c == '=' || c == '!') here = true;
      else if (c == '#') here = lineEnd;
      else if (c == ' ' || (c >= '\t' && c <= '\r')) here = next;
      else here = false;
      if (c == '\n' || (!unixLines && (c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029'))) lineEnd = here;
      next2 = next;
      next = here;
    }
    return false;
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
