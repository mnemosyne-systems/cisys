/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class CronTest {
  private static final ZoneId UTC = ZoneId.of("UTC");

  private static Instant next(String cron, String after, String zone) {
    return Cron.parse(cron).next(Instant.parse(after), ZoneId.of(zone));
  }

  private static Instant mostRecent(String cron, String at, String zone) {
    return Cron.parse(cron).mostRecentAtOrBefore(Instant.parse(at), ZoneId.of(zone));
  }

  @Test
  void nightly() {
    assertEquals(
        Instant.parse("2026-11-30T02:00:00Z"), next("0 2 * * *", "2026-11-30T01:59:30Z", "UTC"));
    assertEquals(
        Instant.parse("2026-12-01T02:00:00Z"), next("0 2 * * *", "2026-11-30T02:00:00Z", "UTC"));
  }

  @Test
  void stepsRangesListsAndNames() {
    assertEquals(
        Instant.parse("2026-11-30T10:15:00Z"), next("*/15 * * * *", "2026-11-30T10:00:00Z", "UTC"));
    // 2026-11-28 is a Saturday; the next weekday run is Monday.
    assertEquals(
        Instant.parse("2026-11-30T09:30:00Z"),
        next("30 9 * * MON-FRI", "2026-11-28T00:00:00Z", "UTC"));
    assertEquals(
        Instant.parse("2027-01-01T00:00:00Z"),
        next("0 0 1 jan,jul *", "2026-07-02T00:00:00Z", "UTC"));
    // Day of week 7 is Sunday; 2026-11-29 is a Sunday.
    assertEquals(
        Instant.parse("2026-11-29T00:00:00Z"), next("0 0 * * 7", "2026-11-28T12:00:00Z", "UTC"));
  }

  @Test
  void restrictedDayFieldsMatchEither() {
    // The 1st, or any Friday: 2026-12-04 is a Friday, before 2027-01-01.
    assertEquals(
        Instant.parse("2026-12-04T00:00:00Z"), next("0 0 1 * 5", "2026-12-01T00:00:00Z", "UTC"));
  }

  @Test
  void usesTheTimeZone() {
    assertEquals(
        Instant.parse("2026-11-30T01:00:00Z"),
        next("0 2 * * *", "2026-11-30T00:00:00Z", "Europe/Berlin"));
  }

  @Test
  void daylightSavingGapMovesForward() {
    // 2026-03-29 02:30 does not exist in Berlin; it runs at 03:30 local, 01:30 UTC.
    assertEquals(
        Instant.parse("2026-03-29T01:30:00Z"),
        next("30 2 * * *", "2026-03-28T12:00:00Z", "Europe/Berlin"));
  }

  @Test
  void daylightSavingGapStillOffersShiftedSlotAfterTransition() {
    assertEquals(
        Instant.parse("2026-03-29T01:30:00Z"),
        next("30 2 * * *", "2026-03-29T01:00:00Z", "Europe/Berlin"));
    assertEquals(
        Instant.parse("2026-03-29T01:30:00Z"),
        next("30 2 * * *", "2026-03-29T01:29:59Z", "Europe/Berlin"));
    assertEquals(
        Instant.parse("2026-03-30T00:30:00Z"),
        next("30 2 * * *", "2026-03-29T01:30:00Z", "Europe/Berlin"));
  }

  @Test
  void daylightSavingGapChoosesEarlierInstantOverEarlierWallTime() {
    // Lord Howe shifts missing 02:15 to 02:45, so the regular 02:30 slot runs first.
    assertEquals(
        Instant.parse("2026-10-03T15:30:00Z"),
        next("15,30 2 * * *", "2026-10-03T15:29:59Z", "Australia/Lord_Howe"));
    assertEquals(
        Instant.parse("2026-10-03T15:45:00Z"),
        next("15,30 2 * * *", "2026-10-03T15:30:00Z", "Australia/Lord_Howe"));
  }

  @Test
  void daylightSavingGapCanShiftSlotAcrossMidnight() {
    // Apia skipped December 30 in 2011, moving its noon slot to noon on December 31.
    assertEquals(
        Instant.parse("2011-12-30T22:00:00Z"),
        next("0 12 30 12 *", "2011-12-30T10:00:00Z", "Pacific/Apia"));
  }

  @Test
  void daylightSavingOverlapRunsOnce() {
    // 2026-10-25 02:30 happens twice in Berlin; only the first one runs.
    Instant first = next("30 2 * * *", "2026-10-24T12:00:00Z", "Europe/Berlin");
    assertEquals(Instant.parse("2026-10-25T00:30:00Z"), first);
    assertEquals(
        Instant.parse("2026-10-26T01:30:00Z"),
        Cron.parse("30 2 * * *").next(first, ZoneId.of("Europe/Berlin")));
    assertEquals(
        Instant.parse("2026-10-26T01:30:00Z"),
        next("30 2 * * *", "2026-10-25T01:15:00Z", "Europe/Berlin"));
  }

  @Test
  void leapDay() {
    assertEquals(
        Instant.parse("2028-02-29T00:00:00Z"), next("0 0 29 2 *", "2026-03-01T00:00:00Z", "UTC"));
  }

  @Test
  void rejectsInvalidExpressions() {
    for (String bad :
        new String[] {
          "",
          "* * * *",
          "* * * * * *",
          "60 * * * *",
          "* 24 * * *",
          "* * 0 * *",
          "* * * 13 *",
          "* * * * 8",
          "5-1 * * * *",
          "*/0 * * * *",
          "a * * * *",
          "0 0 30 2 *"
        }) {
      assertThrows(IllegalArgumentException.class, () -> Cron.parse(bad), bad);
    }
    assertThrows(IllegalArgumentException.class, () -> Cron.parse(null));
  }

  @Test
  void nextIsAlwaysAfter() {
    Instant now = Instant.parse("2026-11-30T10:00:00Z");
    assertEquals(Instant.parse("2026-11-30T10:01:00Z"), Cron.parse("* * * * *").next(now, UTC));
  }

  @Test
  void mostRecentPicksLatestInstantAfterLordHoweGap() {
    String cron = "15,30 2 * * *";
    String zone = "Australia/Lord_Howe";
    assertEquals(
        Instant.parse("2026-10-03T15:30:00Z"), mostRecent(cron, "2026-10-03T15:44:59Z", zone));
    assertEquals(
        Instant.parse("2026-10-03T15:45:00Z"), mostRecent(cron, "2026-10-03T15:45:00Z", zone));
    assertEquals(
        Instant.parse("2026-10-03T15:45:00Z"), mostRecent(cron, "2026-10-03T15:49:54Z", zone));
    assertEquals(
        Instant.parse("2026-10-03T15:45:00Z"), mostRecent(cron, "2026-10-04T14:00:00Z", zone));
  }

  @Test
  void mostRecentAtOrBeforeMatchesExactAndPrevious() {
    assertEquals(
        Instant.parse("2026-11-30T02:00:00Z"),
        mostRecent("0 2 * * *", "2026-11-30T02:00:00Z", "UTC"));
    assertEquals(
        Instant.parse("2026-11-30T02:00:00Z"),
        mostRecent("0 2 * * *", "2026-11-30T02:00:30Z", "UTC"));
    assertEquals(
        Instant.parse("2026-11-29T02:00:00Z"),
        mostRecent("0 2 * * *", "2026-11-30T01:59:59Z", "UTC"));
    assertEquals(
        Instant.parse("2026-11-30T01:00:00Z"),
        mostRecent("0 2 * * *", "2026-11-30T01:05:00Z", "Europe/Berlin"));
    assertEquals(
        Instant.parse("2026-03-29T01:30:00Z"),
        mostRecent("30 2 * * *", "2026-03-29T01:30:10Z", "Europe/Berlin"));
    assertEquals(
        Instant.parse("2026-03-28T01:30:00Z"),
        mostRecent("30 2 * * *", "2026-03-29T00:45:00Z", "Europe/Berlin"));
    assertEquals(
        Instant.parse("2026-10-25T00:30:00Z"),
        mostRecent("30 2 * * *", "2026-10-25T01:30:10Z", "Europe/Berlin"));
    assertEquals(
        Instant.parse("2024-02-29T00:00:00Z"),
        mostRecent("0 0 29 2 *", "2026-03-01T00:00:00Z", "UTC"));
  }
}
