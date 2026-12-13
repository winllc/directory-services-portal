package com.winllc.dsp.service;

import com.unboundid.util.StaticUtils;
import java.text.ParseException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/**
 * Dates as date fields hold them: {@code yyyy-mm-dd}; {@code yyyymmdd}; or an LDAP generalized
 * time ({@code 20261231000000Z}, {@code 20261231230000-0500}), whose date is taken in UTC, the
 * zone the portal's "today" is in (ENT-22). The same rules are in {@code shared/src/validation.ts}
 * ({@code isDateValue}), checked against each other by the parity fixture.
 */
public final class Dates {
  private static final DateTimeFormatter COMPACT = DateTimeFormatter.BASIC_ISO_DATE;
  /** A date with an hour, minutes and seconds but no zone: read as UTC, as before (not a generalized time). */
  private static final Pattern DIGITS = Pattern.compile("\\d{8}(?:\\d{2}(?:\\d{2}(?:\\d{2})?)?)?");
  /**
   * A generalized time as RFC 4517 writes it, with ASCII digits: the hour, optional minutes and
   * seconds, an optional fraction, then Z or an offset of hours and optional minutes. UnboundID's
   * decoder alone also takes {@code +05:00}, {@code +123} and other scripts' digits, which no
   * directory writes and the browser's check (validation.ts) does not take either.
   */
  private static final Pattern GENERALIZED =
      Pattern.compile("\\d{10}(?:\\d{2}(?:\\d{2})?)?(?:\\.\\d+)?(?:Z|[+-]\\d{2}(?:\\d{2})?)");
  /** The syntax OID of LDAP's Generalized Time. */
  public static final String GENERALIZED_TIME_SYNTAX = "1.3.6.1.4.1.1466.115.121.1.24";

  private Dates() {}

  /** The date of {@code v}, or null when it isn't one. */
  public static LocalDate parse(String v) {
    if (v == null) return null;
    String s = v.trim();
    try {
      if (s.length() == 10 && s.charAt(4) == '-') return LocalDate.parse(s);
      if (DIGITS.matcher(s).matches()) return LocalDate.parse(s.substring(0, 8), COMPACT);
      if (GENERALIZED.matcher(s).matches()) {
        return StaticUtils.decodeGeneralizedTime(s).toInstant().atZone(ZoneOffset.UTC).toLocalDate();
      }
    } catch (DateTimeParseException | ParseException e) {
      return null;
    }
    return null;
  }

  /**
   * {@code date} written the way {@code like} (the current value) is: a generalized time in UTC
   * ({@code like}'s time of day kept when it was in UTC), or {@code yyyymmdd}, or {@code yyyy-mm-dd}.
   * Without a current value, a generalized time when the attribute's syntax is one
   * ({@code generalizedTime}), which the directory would refuse {@code yyyy-mm-dd} for.
   */
  public static String format(LocalDate date, String like, boolean generalizedTime) {
    String l = like == null ? "" : like.trim();
    // Digits only (yyyymmdd, or with a time and no zone): kept as they are.
    if (DIGITS.matcher(l).matches() && !(generalizedTime && l.length() > 8)) return date.format(COMPACT) + l.substring(8);
    boolean likeTime = l.length() > 8 && Character.isDigit(l.charAt(4));
    if (likeTime || generalizedTime) {
      // The current value's time of day when it was in UTC; otherwise midnight UTC, so that the date
      // read back (in UTC) is the one written.
      String time = likeTime && l.endsWith("Z") && l.length() >= 15 && DIGITS.matcher(l.substring(0, 14)).matches()
          ? l.substring(8) : "000000Z";
      return date.format(COMPACT) + time;
    }
    return date.toString();
  }
}
