/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.zone.ZoneOffsetTransition;
import java.util.BitSet;
import java.util.Locale;
import java.util.Map;

/**
 * A standard five-field cron expression: minute, hour, day of month, month, day of week. Fields
 * accept {@code *}, numbers, ranges, lists and steps; months and days also accept their English
 * three-letter names, and day of week 7 is Sunday. As in cron, when both day fields are restricted
 * a day matches either one.
 */
public final class Cron {
  private static final Map<String, Integer> MONTHS =
      Map.ofEntries(
          Map.entry("JAN", 1),
          Map.entry("FEB", 2),
          Map.entry("MAR", 3),
          Map.entry("APR", 4),
          Map.entry("MAY", 5),
          Map.entry("JUN", 6),
          Map.entry("JUL", 7),
          Map.entry("AUG", 8),
          Map.entry("SEP", 9),
          Map.entry("OCT", 10),
          Map.entry("NOV", 11),
          Map.entry("DEC", 12));

  private static final Map<String, Integer> DAYS =
      Map.of("SUN", 0, "MON", 1, "TUE", 2, "WED", 3, "THU", 4, "FRI", 5, "SAT", 6);

  /** How far ahead {@link #next} looks; covers every valid expression, including 29 February. */
  private static final int MAX_DAYS = 366 * 8;

  private final BitSet minutes, hours, daysOfMonth, months, daysOfWeek;
  private final boolean anyDayOfMonth, anyDayOfWeek;

  private Cron(String[] fields) {
    minutes = field(fields[0], 0, 59, Map.of());
    hours = field(fields[1], 0, 23, Map.of());
    daysOfMonth = field(fields[2], 1, 31, Map.of());
    months = field(fields[3], 1, 12, MONTHS);
    daysOfWeek = field(fields[4], 0, 7, DAYS);
    if (daysOfWeek.get(7)) {
      daysOfWeek.set(0);
    }
    anyDayOfMonth = fields[2].equals("*");
    anyDayOfWeek = fields[4].equals("*");
  }

  /** Parses an expression; throws {@link IllegalArgumentException} with a short reason. */
  public static Cron parse(String expression) {
    if (expression == null || expression.isBlank()) {
      throw new IllegalArgumentException("A cron expression is required");
    }
    String[] fields = expression.trim().toUpperCase(Locale.ROOT).split("\\s+");
    if (fields.length != 5) {
      throw new IllegalArgumentException(
          "A cron expression has five fields: minute hour day-of-month month day-of-week");
    }
    Cron cron = new Cron(fields);
    if (cron.next(Instant.EPOCH, ZoneId.of("UTC")) == null) {
      throw new IllegalArgumentException("The cron expression never matches a date");
    }
    return cron;
  }

  /** The first matching minute strictly after {@code after} in {@code zone}, or null if none. */
  public Instant next(Instant after, ZoneId zone) {
    LocalDateTime from =
        LocalDateTime.ofInstant(after, zone).truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
    // Include a transition at exactly 'after'. Its shifted slots may still be in the future.
    ZoneOffsetTransition transition = zone.getRules().previousTransition(after.plusNanos(1));
    if (transition != null
        && transition.isGap()
        && after.isBefore(transition.getInstant().plus(transition.getDuration()))) {
      from = transition.getDateTimeBefore();
    }

    Instant shifted = null;
    LocalDate day = from.toLocalDate();
    for (int i = 0; i < MAX_DAYS; i++, day = day.plusDays(1)) {
      if (!matches(day)) {
        continue;
      }
      LocalTime start = i == 0 ? from.toLocalTime() : LocalTime.MIDNIGHT;
      for (int h = hours.nextSetBit(start.getHour()); h >= 0; h = hours.nextSetBit(h + 1)) {
        int first = h == start.getHour() ? start.getMinute() : 0;
        for (int m = minutes.nextSetBit(first); m >= 0; m = minutes.nextSetBit(m + 1)) {
          LocalDateTime slot = day.atTime(h, m);
          ZonedDateTime resolved = slot.atZone(zone);
          Instant candidate = resolved.toInstant();
          if (!candidate.isAfter(after)) {
            continue;
          }
          // A shifted slot can run later than a regular slot that follows it in wall-clock order.
          if (resolved.toLocalDateTime().equals(slot)) {
            return shifted != null && shifted.isBefore(candidate) ? shifted : candidate;
          }
          if (shifted == null || candidate.isBefore(shifted)) {
            shifted = candidate;
          }
        }
      }
    }
    return shifted;
  }

  /** The most recent matching minute at or before {@code at} in {@code zone}, or null if none. */
  public Instant mostRecentAtOrBefore(Instant at, ZoneId zone) {
    LocalDate day = LocalDateTime.ofInstant(at, zone).toLocalDate();
    for (int i = 0; i < MAX_DAYS; i++, day = day.minusDays(1)) {
      if (!matches(day)) {
        continue;
      }
      for (int h = 23; h >= 0; h--) {
        if (!hours.get(h)) {
          continue;
        }
        for (int m = 59; m >= 0; m--) {
          if (!minutes.get(m)) {
            continue;
          }
          Instant candidate = ZonedDateTime.of(day, LocalTime.of(h, m), zone).toInstant();
          if (!candidate.isAfter(at)) {
            return latestAfterGap(candidate, at, zone);
          }
        }
      }
    }
    return null;
  }

  private Instant latestAfterGap(Instant candidate, Instant at, ZoneId zone) {
    // Use the candidate's transition so a later lookup can still recover an older shifted slot.
    ZoneOffsetTransition transition = zone.getRules().previousTransition(candidate.plusNanos(1));
    if (transition == null
        || !transition.isGap()
        || !candidate.isBefore(transition.getInstant().plus(transition.getDuration()))) {
      return candidate;
    }

    // Within the shifted interval, an earlier wall-clock slot can be the later instant.
    LocalDateTime start = transition.getDateTimeBefore();
    LocalDateTime slot = start.truncatedTo(ChronoUnit.MINUTES);
    if (slot.isBefore(start)) {
      slot = slot.plusMinutes(1);
    }
    Instant latest = candidate;
    for (; slot.isBefore(transition.getDateTimeAfter()); slot = slot.plusMinutes(1)) {
      Instant shifted = slot.toInstant(transition.getOffsetBefore());
      if (shifted.isAfter(at)) {
        break;
      }
      if (shifted.isAfter(latest)
          && hours.get(slot.getHour())
          && minutes.get(slot.getMinute())
          && matches(slot.toLocalDate())) {
        latest = shifted;
      }
    }
    return latest;
  }

  private boolean matches(LocalDate day) {
    if (!months.get(day.getMonthValue())) {
      return false;
    }
    boolean dom = daysOfMonth.get(day.getDayOfMonth());
    boolean dow = daysOfWeek.get(day.getDayOfWeek().getValue() % 7);
    if (anyDayOfMonth || anyDayOfWeek) {
      return dom && dow;
    }
    return dom || dow;
  }

  private static BitSet field(String text, int min, int max, Map<String, Integer> names) {
    BitSet bits = new BitSet(max + 1);
    for (String part : text.split(",", -1)) {
      String range = part;
      int step = 1;
      int slash = part.indexOf('/');
      if (slash >= 0) {
        range = part.substring(0, slash);
        step = number(part.substring(slash + 1), 1, max, Map.of(), text);
      }
      int lo, hi;
      if (range.equals("*")) {
        lo = min;
        hi = max;
      } else {
        int dash = range.indexOf('-');
        if (dash >= 0) {
          lo = number(range.substring(0, dash), min, max, names, text);
          hi = number(range.substring(dash + 1), min, max, names, text);
          if (lo > hi) {
            throw invalid(text);
          }
        } else {
          lo = number(range, min, max, names, text);
          hi = slash >= 0 ? max : lo;
        }
      }
      for (int v = lo; v <= hi; v += step) {
        bits.set(v);
      }
    }
    return bits;
  }

  private static int number(
      String value, int min, int max, Map<String, Integer> names, String field) {
    Integer named = names.get(value);
    if (named != null) {
      return named;
    }
    if (!value.matches("\\d{1,2}")) {
      throw invalid(field);
    }
    int n = Integer.parseInt(value);
    if (n < min || n > max) {
      throw invalid(field);
    }
    return n;
  }

  private static IllegalArgumentException invalid(String field) {
    return new IllegalArgumentException("Invalid cron field: " + field);
  }
}
