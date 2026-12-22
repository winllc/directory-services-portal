package com.winllc.dsp.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Parses a user-supplied regular expression, refuses those the regex engine could spend unbounded
 * time on, and writes the rest back out in a canonical form, which is what {@link SafeRegex}
 * compiles (so what runs is exactly what was checked).
 *
 * <p>{@link SafeRegex} stops a match once it has read too many characters for too long. The
 * engine can also loop or backtrack without reading anything, and then no time budget applies:
 * a repeated part that matches nothing ({@code (?:\z){2147483647}}), or a run of choices
 * between parts that match nothing ({@code (?:$|$)(?:$|$)...}), runs until the server restarts.
 * A lookbehind is a loop of its own: the engine tries every place it could start, from its
 * shortest match to its longest, and a body that fails on an assertion reads nothing at any of them;
 * one lookbehind inside another multiplies the two loops ({@code (?<!(?<!\zb{0,30})\zb{0,30})}, thirty
 * deep, ran for minutes on a ten-character value). So, besides counts above {@value #MAX_REPEAT}, a
 * pattern is refused when:
 *
 * <ul>
 *   <li>a part repeated more than once can match without reading a character;
 *   <li>it has more than {@value #MAX_EMPTY_CHOICES} ways in all of matching nothing;
 *   <li>a lookbehind is inside another lookaround, has more than {@value #MAX_LOOKBEHIND_WINDOW}
 *       places to start ({@link Unstoppable}), or the lookbehinds have more than
 *       {@value #MAX_LOOKBEHIND_TOTAL} between them.
 * </ul>
 *
 * <p>Between two characters read, the work is then bounded by the pattern's size. Back-references,
 * nested character classes and intersections, {@code \Q} inside a class, the comments flag
 * ({@code x}), {@code \N{...}} and {@code \b{g}} are not accepted.
 */
final class RegexCheck {
  /** Largest repetition count. */
  static final int MAX_REPEAT = 1000;
  /** Most ways of matching nothing, over the whole pattern. */
  static final int MAX_EMPTY_CHOICES = 16;
  /** Most places one lookbehind may start at: its longest match less its shortest, plus one. */
  static final int MAX_LOOKBEHIND_WINDOW = 32;
  /** Most places the lookbehinds of one pattern may start at, together. */
  static final int MAX_LOOKBEHIND_TOTAL = 64;
  /** A length without an upper bound. */
  private static final long UNBOUNDED = Long.MAX_VALUE / 4;

  /**
   * A pattern the engine could run on for a time no budget stops, however it is used: also refused
   * when it is one stored earlier ({@link SafeRegex#compileStored}).
   */
  static final class Unstoppable extends IllegalArgumentException {
    Unstoppable(String message) {
      super(message);
    }
  }

  sealed interface Node permits Lit, Raw, Flags, Seq, Alt, Group, Repeat {}

  /** One character. */
  record Lit(int cp) implements Node {}

  /** A character class, {@code .}, {@code \d}, {@code \R}, ... ({@code consumes}) or an anchor ({@code ^}, {@code \b}, ...). */
  record Raw(String text, boolean consumes) implements Node {}

  /** Inline flags, e.g. {@code (?i)}. */
  record Flags(String text) implements Node {}

  record Seq(List<Node> items) implements Node {}

  record Alt(List<Node> branches) implements Node {}

  /** A group; {@code open} is its opening, e.g. {@code (}, {@code (?:}, {@code (?<name>}, {@code (?=}. */
  record Group(String open, Node body) implements Node {
    boolean lookaround() {
      return open.startsWith("(?=") || open.startsWith("(?!") || lookbehind();
    }

    boolean lookbehind() {
      return open.startsWith("(?<=") || open.startsWith("(?<!");
    }
  }

  /** {@code max} -1: unbounded. {@code mode} "", "?" (lazy) or "+" (possessive). */
  record Repeat(Node atom, int min, int max, String mode) implements Node {}

  private final String s;
  private int i;

  private RegexCheck(String s) {
    this.s = s;
  }

  /** The canonical form of {@code regex}; throws IllegalArgumentException with a readable message. */
  static String canonical(String regex) {
    RegexCheck p = new RegexCheck(regex);
    Node root = p.alternation();
    if (p.i < regex.length()) throw new IllegalArgumentException("Unmatched closing parenthesis");
    checkRepeats(root);
    int[] starts = {0};
    checkLookbehinds(root, false, starts);
    if (emptyChoices(root) > MAX_EMPTY_CHOICES) {
      throw new IllegalArgumentException("The pattern has too many ways of matching nothing (parts such as ^, $, \\b, "
          + "lookarounds or optional parts that can match nothing, chained or as alternatives)");
    }
    StringBuilder out = new StringBuilder(regex.length() + 16);
    write(root, out);
    return out.toString();
  }

  // ---------------------------------------------------------------------------
  // Checks
  // ---------------------------------------------------------------------------

  /** Whether the node can match without reading a character (somewhere in some input). */
  static boolean nullable(Node n) {
    return switch (n) {
      case Lit l -> false;
      case Raw r -> !r.consumes();
      case Flags f -> true;
      case Seq q -> q.items().stream().allMatch(RegexCheck::nullable);
      case Alt a -> a.branches().stream().anyMatch(RegexCheck::nullable);
      case Group g -> g.lookaround() || nullable(g.body());
      case Repeat r -> r.min() == 0 || nullable(r.atom());
    };
  }

  private static void checkRepeats(Node n) {
    switch (n) {
      case Seq q -> q.items().forEach(RegexCheck::checkRepeats);
      case Alt a -> a.branches().forEach(RegexCheck::checkRepeats);
      case Group g -> checkRepeats(g.body());
      case Repeat r -> {
        if ((r.max() < 0 || r.max() > 1) && nullable(r.atom())) {
          throw new IllegalArgumentException("A repeated part must match at least one character each time; \""
              + text(r.atom()) + "\" can match nothing");
        }
        checkRepeats(r.atom());
      }
      default -> {}
    }
  }

  /**
   * Lookbehinds: none inside another lookaround, and a bounded number of places to start at, each
   * and together ({@code starts} adds them up).
   */
  private static void checkLookbehinds(Node n, boolean insideLookaround, int[] starts) {
    switch (n) {
      case Seq q -> q.items().forEach(x -> checkLookbehinds(x, insideLookaround, starts));
      case Alt a -> a.branches().forEach(x -> checkLookbehinds(x, insideLookaround, starts));
      case Repeat r -> checkLookbehinds(r.atom(), insideLookaround, starts);
      case Group g -> {
        if (g.lookbehind()) {
          if (insideLookaround) {
            throw new Unstoppable("A lookbehind inside another lookaround is not accepted: \"" + text(g) + "\"");
          }
          long[] w = width(g.body());
          if (w[1] >= UNBOUNDED) {
            throw new Unstoppable("A lookbehind needs a longest length; \"" + text(g) + "\" has none (use a count such as {1,8} in place of * or +)");
          }
          long window = w[1] - w[0] + 1;
          if (window > MAX_LOOKBEHIND_WINDOW) {
            throw new Unstoppable("A lookbehind's longest and shortest match may differ by at most " + (MAX_LOOKBEHIND_WINDOW - 1)
                + " characters; \"" + text(g) + "\" matches " + w[0] + " to " + w[1]);
          }
          starts[0] += (int) window;
          if (starts[0] > MAX_LOOKBEHIND_TOTAL) {
            throw new Unstoppable("The pattern's lookbehinds have too many lengths to try between them (more than " + MAX_LOOKBEHIND_TOTAL
                + "); give them fixed lengths, or use fewer");
          }
        }
        checkLookbehinds(g.body(), insideLookaround || g.lookaround(), starts);
      }
      default -> {}
    }
  }

  /**
   * The shortest and the longest match of a node, in characters as the engine counts them for a
   * lookbehind (code points; {@code \R} is one or two, {@code \X} has no longest).
   */
  static long[] width(Node n) {
    return switch (n) {
      case Lit l -> new long[] {1, 1};
      case Raw r -> !r.consumes() ? new long[] {0, 0}
          : r.text().equals("\\R") ? new long[] {1, 2}
          : r.text().equals("\\X") ? new long[] {1, UNBOUNDED} : new long[] {1, 1};
      case Flags f -> new long[] {0, 0};
      case Seq q -> {
        long min = 0;
        long max = 0;
        for (Node x : q.items()) {
          long[] w = width(x);
          min = Math.min(UNBOUNDED, min + w[0]);
          max = Math.min(UNBOUNDED, max + w[1]);
        }
        yield new long[] {min, max};
      }
      case Alt a -> {
        long min = UNBOUNDED;
        long max = 0;
        for (Node x : a.branches()) {
          long[] w = width(x);
          min = Math.min(min, w[0]);
          max = Math.max(max, w[1]);
        }
        yield new long[] {min, max};
      }
      case Group g -> g.lookaround() ? new long[] {0, 0} : width(g.body());
      case Repeat r -> {
        long[] w = width(r.atom());
        long max = w[1] == 0 ? 0 : r.max() < 0 || w[1] >= UNBOUNDED ? UNBOUNDED : Math.min(UNBOUNDED, w[1] * r.max());
        yield new long[] {Math.min(UNBOUNDED, w[0] * r.min()), max};
      }
    };
  }

  /**
   * An upper bound on the ways of matching nothing: the product of the choices between parts that
   * can each match nothing (saturating). Every run of the pattern that reads nothing takes one of them.
   */
  static long emptyChoices(Node n) {
    long v = switch (n) {
      case Seq q -> product(q.items());
      case Alt a -> {
        long k = a.branches().stream().filter(RegexCheck::nullable).count();
        yield times(Math.max(1, k), product(a.branches()));
      }
      case Group g -> emptyChoices(g.body());
      case Repeat r -> times(r.min() == 0 && nullable(r.atom()) ? 2 : 1, emptyChoices(r.atom()));
      default -> 1;
    };
    return Math.min(v, Integer.MAX_VALUE);
  }

  private static long product(List<Node> nodes) {
    long p = 1;
    for (Node n : nodes) p = times(p, emptyChoices(n));
    return p;
  }

  private static long times(long a, long b) {
    return a > Integer.MAX_VALUE / Math.max(1, b) ? Integer.MAX_VALUE : a * b;
  }

  /** The canonical text of a node, for messages. */
  private static String text(Node n) {
    StringBuilder sb = new StringBuilder();
    write(n, sb);
    return sb.length() > 60 ? sb.substring(0, 60) + "..." : sb.toString();
  }

  // ---------------------------------------------------------------------------
  // Canonical form
  // ---------------------------------------------------------------------------

  private static void write(Node n, StringBuilder out) {
    switch (n) {
      case Lit l -> literal(l.cp(), out);
      case Raw r -> out.append(r.text());
      case Flags f -> out.append(f.text());
      case Seq q -> q.items().forEach(x -> write(x, out));
      case Alt a -> {
        for (int k = 0; k < a.branches().size(); k++) {
          if (k > 0) out.append('|');
          write(a.branches().get(k), out);
        }
      }
      case Group g -> {
        out.append(g.open());
        write(g.body(), out);
        out.append(')');
      }
      case Repeat r -> {
        write(r.atom(), out);
        if (r.min() == 0 && r.max() < 0) out.append('*');
        else if (r.min() == 1 && r.max() < 0) out.append('+');
        else if (r.min() == 0 && r.max() == 1) out.append('?');
        else if (r.max() < 0) out.append('{').append(r.min()).append(",}");
        else if (r.min() == r.max()) out.append('{').append(r.min()).append('}');
        else out.append('{').append(r.min()).append(',').append(r.max()).append('}');
        out.append(r.mode());
      }
    }
  }

  /** Letters and digits as they are, anything else as \x{...}: a literal in any context. */
  static void literal(int cp, StringBuilder out) {
    if (cp < 128 && Character.isLetterOrDigit(cp)) out.append((char) cp);
    else out.append("\\x{").append(Integer.toHexString(cp).toUpperCase(Locale.ROOT)).append('}');
  }

  // ---------------------------------------------------------------------------
  // Parser
  // ---------------------------------------------------------------------------

  private boolean more() {
    return i < s.length();
  }

  private int peek() {
    return s.codePointAt(i);
  }

  private int next() {
    int c = s.codePointAt(i);
    i += Character.charCount(c);
    return c;
  }

  private boolean at(String token) {
    return s.startsWith(token, i);
  }

  private static IllegalArgumentException bad(String message) {
    return new IllegalArgumentException(message);
  }

  private Node alternation() {
    List<Node> branches = new ArrayList<>();
    branches.add(sequence());
    while (more() && peek() == '|') {
      i++;
      branches.add(sequence());
    }
    return branches.size() == 1 ? branches.get(0) : new Alt(branches);
  }

  private Node sequence() {
    List<Node> items = new ArrayList<>();
    while (more()) {
      int c = peek();
      if (c == '|' || c == ')') break;
      if (c == '*' || c == '+' || c == '?' || c == '{') {
        repeat(items);
        continue;
      }
      if (at("\\Q")) {
        i += 2;
        int end = s.indexOf("\\E", i);
        int stop = end < 0 ? s.length() : end;
        while (i < stop) items.add(new Lit(next()));
        if (end >= 0) i += 2;
        continue;
      }
      items.add(atom());
    }
    return items.size() == 1 ? items.get(0) : new Seq(items);
  }

  private void repeat(List<Node> items) {
    int start = i;
    int c = next();
    int min;
    int max;
    switch (c) {
      case '*' -> {
        min = 0;
        max = -1;
      }
      case '+' -> {
        min = 1;
        max = -1;
      }
      case '?' -> {
        min = 0;
        max = 1;
      }
      default -> {
        min = number();
        if (min < 0) throw bad("Write \\{ to match a brace");
        if (more() && peek() == ',') {
          i++;
          // {n,} is unbounded; anything else after the comma must be a count.
          max = more() && peek() == '}' ? -1 : number();
          if (max < 0 && !(more() && peek() == '}')) throw bad("Write \\{ to match a brace");
        } else {
          max = min;
        }
        if (!more() || peek() != '}') throw bad("Write \\{ to match a brace");
        i++;
        if (max >= 0 && max < min) throw bad("Invalid repetition range {" + s.substring(start + 1, i));
      }
    }
    if (items.isEmpty() || items.get(items.size() - 1) instanceof Flags) {
      throw bad("Nothing to repeat before \"" + s.substring(start, i) + "\"");
    }
    if (items.get(items.size() - 1) instanceof Repeat) {
      throw bad("A part can't be repeated twice in a row; put it in a group, e.g. (?:x{2}){3}");
    }
    String mode = "";
    if (more() && (peek() == '?' || peek() == '+')) mode = String.valueOf((char) next());
    Node atom = items.remove(items.size() - 1);
    items.add(new Repeat(atom, min, max, mode));
  }

  /** Digits as a repetition count; -1 when there are none. */
  private int number() {
    int start = i;
    while (more() && peek() >= '0' && peek() <= '9') i++;
    if (i == start) return -1;
    String digits = s.substring(start, i).replaceFirst("^0+(?=.)", "");
    if (digits.length() > 4 || Integer.parseInt(digits) > MAX_REPEAT) {
      throw bad("Repetition counts above " + MAX_REPEAT + " are not allowed");
    }
    return Integer.parseInt(digits);
  }

  private Node atom() {
    int c = next();
    return switch (c) {
      case '(' -> group();
      case '[' -> characterClass();
      case '.' -> new Raw(".", true);
      case '^' -> new Raw("^", false);
      case '$' -> new Raw("$", false);
      case '\\' -> escape();
      default -> new Lit(c);
    };
  }

  private Node group() {
    String open;
    if (more() && peek() == '?') {
      i++;
      if (at(":")) {
        i++;
        open = "(?:";
      } else if (at("=") || at("!") || at(">")) {
        open = "(?" + (char) next();
      } else if (at("<=") || at("<!")) {
        open = "(?<" + s.charAt(i + 1);
        i += 2;
      } else if (at("<")) {
        i++;
        int start = i;
        while (more() && Character.isLetterOrDigit(peek()) && peek() < 128) i++;
        String name = s.substring(start, i);
        if (name.isEmpty() || !Character.isLetter(name.charAt(0)) || !more() || peek() != '>') {
          throw bad("A group name must start with a letter and contain only letters and digits");
        }
        i++;
        open = "(?<" + name + ">";
      } else {
        int start = i;
        while (more() && (Character.isLetter(peek()) || peek() == '-')) i++;
        String flags = s.substring(start, i);
        if (flags.isEmpty() || !more() || (peek() != ')' && peek() != ':')) throw bad("Unknown group construct (?" + flags);
        if (flags.indexOf('x') >= 0) throw bad("The x (comments) flag is not supported");
        if (!flags.matches("[idmsuU]*(-[idmsuU]*)?")) throw bad("Unknown flag in (?" + flags);
        if (next() == ')') return new Flags("(?" + flags + ")");
        open = "(?" + flags + ":";
      }
    } else {
      open = "(";
    }
    Node body = alternation();
    if (!more() || peek() != ')') throw bad("Unclosed group");
    i++;
    return new Group(open, body);
  }

  /** After a backslash, outside a character class. */
  private Node escape() {
    if (!more()) throw bad("The pattern ends with a lone backslash");
    int c = peek();
    switch (c) {
      case 'd', 'D', 'w', 'W', 's', 'S', 'h', 'H', 'v', 'V', 'R', 'X' -> {
        i++;
        return new Raw("\\" + (char) c, true);
      }
      case 'p', 'P' -> {
        i++;
        return new Raw(property(c), true);
      }
      case 'b' -> {
        i++;
        if (more() && peek() == '{') throw bad("\\b{...} is not supported");
        return new Raw("\\b", false);
      }
      case 'B', 'A', 'z', 'Z', 'G' -> {
        i++;
        return new Raw("\\" + (char) c, false);
      }
      case 'k', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> throw bad("Back-references are not supported");
      case 'N' -> throw bad("\\N{...} is not supported");
      case 'Q', 'E' -> throw bad("Unexpected \\" + (char) c);
      default -> {
        return new Lit(literalEscape());
      }
    }
  }

  /** \p{Name}, \pL, \P{...}: the backslash and p are read. */
  private String property(int p) {
    String name;
    if (more() && peek() == '{') {
      int end = s.indexOf('}', i);
      if (end < 0) throw bad("Unclosed \\" + (char) p + "{");
      name = s.substring(i + 1, end);
      i = end + 1;
    } else if (more() && Character.isLetter(peek()) && peek() < 128) {
      name = String.valueOf((char) next());
    } else {
      throw bad("Write \\" + (char) p + "{Name}");
    }
    if (!name.matches("[A-Za-z0-9_=]+")) throw bad("Invalid character property \\" + (char) p + "{" + name + "}");
    return "\\" + (char) p + "{" + name + "}";
  }

  /** An escape that stands for one character (the backslash is read); its code point. */
  private int literalEscape() {
    int c = next();
    switch (c) {
      case 't' -> {
        return '\t';
      }
      case 'n' -> {
        return '\n';
      }
      case 'r' -> {
        return '\r';
      }
      case 'f' -> {
        return '\f';
      }
      case 'a' -> {
        return 7;
      }
      case 'e' -> {
        return 27;
      }
      case '0' -> {
        int v = 0;
        int digits = 0;
        while (digits < 3 && more() && peek() >= '0' && peek() <= '7') {
          int d = peek() - '0';
          if (digits == 2 && v > 037) break;
          v = v * 8 + d;
          i++;
          digits++;
        }
        if (digits == 0) throw bad("Illegal octal escape \\0");
        return v;
      }
      case 'x' -> {
        if (more() && peek() == '{') {
          int end = s.indexOf('}', i);
          if (end < 0) throw bad("Unclosed \\x{");
          int v = hex(s.substring(i + 1, end), 1, 6);
          if (v > Character.MAX_CODE_POINT) throw bad("\\x{...} is beyond the last character");
          i = end + 1;
          return v;
        }
        int v = hex(s.substring(i, Math.min(s.length(), i + 2)), 2, 2);
        i += 2;
        return v;
      }
      case 'u' -> {
        int v = hex(s.substring(i, Math.min(s.length(), i + 4)), 4, 4);
        i += 4;
        if (Character.isHighSurrogate((char) v) && at("\\u") && s.length() >= i + 6) {
          try {
            int low = hex(s.substring(i + 2, i + 6), 4, 4);
            if (Character.isLowSurrogate((char) low)) {
              i += 6;
              return Character.toCodePoint((char) v, (char) low);
            }
          } catch (IllegalArgumentException e) {
            // Not a low surrogate: left for the next escape.
          }
        }
        return v;
      }
      case 'c' -> {
        if (!more()) throw bad("Illegal control escape \\c");
        return next() ^ 64;
      }
      default -> {
        if (c < 128 && Character.isLetterOrDigit(c)) throw bad("Unknown escape \\" + (char) c);
        return c;
      }
    }
  }

  private static int hex(String digits, int min, int max) {
    if (digits.length() < min || digits.length() > max || !digits.matches("[0-9A-Fa-f]+")) throw bad("Illegal hexadecimal escape");
    return Integer.parseInt(digits, 16);
  }

  /** After {@code [}: a class of literals, ranges and class escapes, written out canonically. */
  private Node characterClass() {
    StringBuilder out = new StringBuilder("[");
    if (more() && peek() == '^') {
      i++;
      out.append('^');
    }
    boolean first = true;
    while (true) {
      if (!more()) throw bad("Unclosed character class");
      int c = peek();
      if (c == ']' && !first) {
        i++;
        break;
      }
      first = false;
      if (c == '[') throw bad("Write \\[ to match [ inside a character class");
      if (c == '&' && at("&&")) throw bad("Character class intersection (&&) is not supported");
      int lo;
      if (c == '\\') {
        i++;
        if (!more()) throw bad("Unclosed character class");
        int e = peek();
        if ("dDwWsShHvV".indexOf(e) >= 0 && e < 128) {
          i++;
          out.append('\\').append((char) e);
          continue;
        }
        if (e == 'p' || e == 'P') {
          i++;
          out.append(property(e));
          continue;
        }
        if (e == 'Q') throw bad("\\Q is not supported inside a character class");
        lo = literalEscape();
      } else {
        lo = next();
      }
      // A range, as Java reads one: a literal, '-', then anything but ']' or '['.
      if (more() && peek() == '-' && i + 1 < s.length() && s.charAt(i + 1) != ']' && s.charAt(i + 1) != '[') {
        i++;
        int hi;
        if (peek() == '\\') {
          i++;
          if (!more()) throw bad("Unclosed character class");
          if ("dDwWsShHvVpPQ".indexOf(peek()) >= 0) throw bad("Illegal character range");
          hi = literalEscape();
        } else {
          hi = next();
        }
        if (hi < lo) throw bad("Illegal character range");
        literal(lo, out);
        out.append('-');
        literal(hi, out);
      } else {
        literal(lo, out);
      }
    }
    return new Raw(out.append(']').toString(), true);
  }
}
