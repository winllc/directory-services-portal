package com.winllc.dsp.transfer;

import java.util.ArrayList;
import java.util.List;

/**
 * RFC 4180 CSV for entry export and import.
 *
 * <ul>
 *   <li>Formula injection: a cell that starts with {@code = + - @}, a tab or a carriage return (and
 *       is not a plain number) is written with a leading apostrophe, so spreadsheets show it as text
 *       instead of running it. So is the text after a semicolon, a tab or a line break inside a
 *       value: a spreadsheet whose list separator is the semicolon (most of continental Europe), or
 *       one that reads the file as tab-separated, starts a cell there although this writer did not,
 *       and does not honour the quotes around the value (P2-ENT-06). On import the apostrophes are
 *       removed again, so an exported file imports unchanged.
 *   <li>Several values of a multi-valued attribute share a cell, separated by {@code |}; a
 *       {@code |} or {@code \} inside a value is written {@code \|} or {@code \\}.
 * </ul>
 */
public final class Csv {
  public static final String BOM = "﻿";

  private Csv() {}

  /**
   * True when a spreadsheet might run the cell as a formula: it starts with a tab or CR, or with
   * {@code = + - @} after any leading spaces, tabs or line breaks (spreadsheets trim those), and is
   * not a plain number.
   */
  static boolean risky(String s) {
    if (s.isEmpty()) return false;
    char first = s.charAt(0);
    if (first == '\t' || first == '\r') return true;
    int i = 0;
    while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t' || s.charAt(i) == '\r' || s.charAt(i) == '\n')) i++;
    if (i == s.length()) return false;
    char c = s.charAt(i);
    return (c == '=' || c == '+' || c == '-' || c == '@') && !s.trim().matches("-?\\d+(\\.\\d+)?");
  }

  /** Where a spreadsheet may start a cell this writer did not: its list separator may be the semicolon, or the tab. */
  private static boolean boundary(char c) {
    return c == ';' || c == '\t' || c == '\n' || c == '\r';
  }

  /** The end of the stretch that starts at {@code from}: the next boundary, or the end of the text. */
  private static int stretchEnd(String s, int from) {
    int i = from;
    while (i < s.length() && !boundary(s.charAt(i))) i++;
    return i;
  }

  /**
   * Whether text gets a guard: it is {@link #risky}, or it is apostrophes followed by risky text.
   * The second half is what makes {@link #unguard} exact: text that already starts the way a guarded
   * value does gets one more apostrophe, and loses exactly that one on import.
   */
  private static boolean guarded(String s) {
    int i = 0;
    while (i < s.length() && s.charAt(i) == '\'') i++;
    return risky(i == 0 ? s : s.substring(i));
  }

  /**
   * As {@link #guarded}, for text after a semicolon, tab or line break inside a value, where a
   * reader that starts a cell there takes the value's own quotes for the cell's: a double quote
   * (written {@code ""}) before the formula is then an empty quoted text, and the formula what is
   * left. So quotes and spaces before it do not hide it. LibreOffice Calc 24.2 reads such a cell
   * as text; this is for readers that do not.
   */
  private static boolean guardedInside(String stretch) {
    if (guarded(stretch)) return true;
    int i = 0;
    while (i < stretch.length() && stretch.charAt(i) == '\'') i++;
    boolean quote = false;
    while (i < stretch.length() && (stretch.charAt(i) == '"' || stretch.charAt(i) == ' ')) quote |= stretch.charAt(i++) == '"';
    return quote && risky(stretch.substring(i));
  }

  /** The value with an apostrophe wherever a spreadsheet might otherwise find a formula ({@link #unguard} is its reverse). */
  static String guard(String s) {
    if (s.isEmpty()) return s;
    StringBuilder out = new StringBuilder(s.length() + 4);
    if (guarded(s)) out.append('\'');
    int start = 0;
    for (int i = 0; i < s.length(); i++) {
      if (!boundary(s.charAt(i))) continue;
      out.append(s, start, i + 1);
      start = i + 1;
      if (guardedInside(s.substring(start, stretchEnd(s, start)))) out.append('\'');
    }
    return out.append(s, start, s.length()).toString();
  }

  /** One cell, guarded and quoted as needed. */
  public static String cell(String value) {
    String s = guard(value == null ? "" : value);
    if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) s = "\"" + s.replace("\"", "\"\"") + "\"";
    return s;
  }

  public static void row(StringBuilder out, List<String> cells) {
    for (int i = 0; i < cells.size(); i++) {
      if (i > 0) out.append(',');
      out.append(cell(cells.get(i)));
    }
    out.append("\r\n");
  }

  /** Several values in one cell (escaped, joined with |). */
  public static String join(List<String> values) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) sb.append('|');
      sb.append(values.get(i).replace("\\", "\\\\").replace("|", "\\|"));
    }
    return sb.toString();
  }

  /** The values of a multi-valued cell (the reverse of {@link #join}). */
  public static List<String> split(String cell) {
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    for (int i = 0; i < cell.length(); i++) {
      char c = cell.charAt(i);
      if (c == '\\' && i + 1 < cell.length() && (cell.charAt(i + 1) == '|' || cell.charAt(i + 1) == '\\')) {
        cur.append(cell.charAt(++i));
      } else if (c == '|') {
        out.add(cur.toString());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
    }
    out.add(cur.toString());
    return out;
  }

  /**
   * Removes the formula guards an export added ({@link #guard}): a {@code '} at the start of the
   * cell, or after a semicolon, tab or line break in it, when the text it stands before is what the
   * guard protects. Only then: an apostrophe before anything else is part of the value. What this
   * writer exported is read back exactly. A file from elsewhere is ambiguous by nature, and so is
   * one an earlier release exported, which guarded the start of a cell only: a value that holds
   * {@code '} followed by such text, at its start ({@code '=x}) or after a semicolon, tab or line
   * break ({@code a;'-b}), is read without that apostrophe.
   */
  public static String unguard(String cell) {
    if (cell.length() > 1 && cell.charAt(0) == '\'') {
      // The guards inside come off first: one after a leading tab would hide what the first stood before.
      String rest = withoutInnerGuards(cell.substring(1));
      if (guarded(rest)) return rest;
    }
    return withoutInnerGuards(cell);
  }

  private static String withoutInnerGuards(String s) {
    StringBuilder out = null;
    int start = 0;
    for (int i = 0; i < s.length(); i++) {
      if (!boundary(s.charAt(i))) continue;
      int next = i + 1;
      if (next < s.length() && s.charAt(next) == '\'' && guardedInside(s.substring(next + 1, stretchEnd(s, next + 1)))) {
        if (out == null) out = new StringBuilder(s.length());
        out.append(s, start, next);
        start = next + 1;
      }
    }
    return out == null ? s : out.append(s, start, s.length()).toString();
  }

  /** A parsed record and the line it starts on. */
  public record Record(int line, List<String> cells) {}

  /**
   * Parses CSV text (a leading byte-order mark is ignored); blank lines are skipped. At most
   * {@code maxRecords} records are returned; {@code over} tells whether there were more.
   *
   * @throws IllegalArgumentException on an unterminated quoted cell
   */
  public static List<Record> parse(String text, int maxRecords, boolean[] over) {
    String s = text.startsWith(BOM) ? text.substring(1) : text;
    List<Record> out = new ArrayList<>();
    List<String> cells = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    int line = 1;
    int start = 1;
    boolean quoted = false;
    boolean any = false;
    // Whether the cell has begun: a quote opens a quoted cell only as its first character (RFC 4180;
    // spaces before it are tolerated); inside an unquoted cell it is part of the value (ENT-21).
    boolean begun = false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (quoted) {
        if (c == '"') {
          if (i + 1 < s.length() && s.charAt(i + 1) == '"') {
            cur.append('"');
            i++;
          } else {
            quoted = false;
          }
        } else {
          if (c == '\n' || (c == '\r' && (i + 1 >= s.length() || s.charAt(i + 1) != '\n'))) line++;
          cur.append(c);
        }
        continue;
      }
      // A carriage return alone ends a line too (older Mac files); before a line feed it is part of CRLF.
      if (c == '\r') {
        if (i + 1 < s.length() && s.charAt(i + 1) == '\n') continue;
        c = '\n';
      }
      switch (c) {
        case '"' -> {
          if (begun) {
            cur.append(c);
          } else {
            quoted = true;
            begun = true;
          }
          any = true;
        }
        case ',' -> {
          cells.add(cur.toString());
          cur.setLength(0);
          any = true;
          begun = false;
        }
        case '\n' -> {
          if (any || cur.length() > 0) {
            cells.add(cur.toString());
            if (out.size() >= maxRecords) {
              over[0] = true;
              return out;
            }
            out.add(new Record(start, List.copyOf(cells)));
          }
          cells.clear();
          cur.setLength(0);
          any = false;
          begun = false;
          line++;
          start = line;
        }
        default -> {
          cur.append(c);
          any = true;
          // Spaces before the opening quote are tolerated, as before.
          if (c != ' ' && c != '\t') begun = true;
        }
      }
    }
    if (quoted) throw new IllegalArgumentException("Line " + start + ": a quoted cell is not closed");
    if (any || cur.length() > 0) {
      cells.add(cur.toString());
      if (out.size() >= maxRecords) over[0] = true;
      else out.add(new Record(start, List.copyOf(cells)));
    }
    return out;
  }
}
