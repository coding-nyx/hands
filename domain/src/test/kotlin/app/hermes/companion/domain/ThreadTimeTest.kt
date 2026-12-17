package app.hermes.companion.domain

import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ThreadTimeTest {
    private val zone = ZoneOffset.UTC
    // 2026-09-08T12:00:00Z, a Tuesday
    private val now = 1_788_868_800_000L
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    @Test
    fun relativeReadsLikeAMessagingApp() {
        val uk = Locale.UK
        assertEquals("", ThreadTime.relative(0L, now, zone, uk, true))
        assertEquals("11:55", ThreadTime.relative(now - 5 * minute, now, zone, uk, true))
        assertEquals("09:00", ThreadTime.relative(now - 3 * hour, now, zone, uk, true))
        // A clock slightly ahead is still today.
        assertEquals("12:00", ThreadTime.relative(now + 5_000, now, zone, uk, true))
        assertEquals("Mon", ThreadTime.relative(now - day, now, zone, uk, true))
        assertEquals("Sun", ThreadTime.relative(now - 2 * day, now, zone, uk, true))
        assertEquals("Aug 25", ThreadTime.relative(now - 14 * day, now, zone, Locale.US, true))
        assertEquals("Sep 8, 2025", ThreadTime.relative(now - 365 * day, now, zone, Locale.US, true))
    }

    @Test
    fun twelveAndTwentyFourHourClocks() {
        assertEquals("9:00 AM", ThreadTime.relative(now - 3 * hour, now, zone, Locale.US, false))
        assertEquals("12:00 PM", ThreadTime.relative(now, now, zone, Locale.US, false))
        assertEquals("09:00", ThreadTime.relative(now - 3 * hour, now, zone, Locale.US, true))
        assertEquals("15:00", ThreadTime.relative(now + 3 * hour, now, zone, Locale.US, true))
        // null follows the locale's own style: US is 12-hour (the space before AM may be a narrow no-break space).
        assertEquals("9:00\u202FAM".replace('\u202F', ' '),
            ThreadTime.relative(now - 3 * hour, now, zone, Locale.US, null).replace('\u202F', ' ').replace('\u00A0', ' '))
        assertEquals("09:00", ThreadTime.relative(now - 3 * hour, now, zone, Locale.UK, null))
    }

    @Test
    fun aNonUtcZoneChangesTheClockAndTheDay() {
        val kolkata = ZoneId.of("Asia/Kolkata") // 12:00Z is 17:30 there
        assertEquals("17:30", ThreadTime.relative(now, now, kolkata, Locale.US, true))
        // 18:30Z the day before is exactly midnight today in Kolkata, but still "yesterday" (Mon) in UTC.
        val midnightKolkata = now - 17 * hour - 30 * minute
        assertEquals("00:00", ThreadTime.relative(midnightKolkata, now, kolkata, Locale.US, true))
        assertEquals("Mon", ThreadTime.relative(midnightKolkata, now, zone, Locale.US, true))
    }

    @Test
    fun theDaylightSavingDayStaysOneCalendarDay() {
        val ny = ZoneId.of("America/New_York")
        val sunday = 1_772_982_000_000L // 2026-03-08T11:00 EDT, after the 02:00 spring-forward
        // 01:30 EST the same morning, before the gap: still today.
        assertEquals("01:30", ThreadTime.relative(1_772_951_400_000L, sunday, ny, Locale.US, true))
        // Saturday 15:00 EST is yesterday even though only 20 clock hours passed.
        assertEquals("Sat", ThreadTime.relative(1_772_913_600_000L, sunday, ny, Locale.US, true))
        assertEquals("Yesterday", ThreadTime.dayGroup(1_772_913_600_000L, sunday, ny))
    }

    @Test
    fun theNewYearBoundaryAddsTheYear() {
        val jan2 = 1_798_891_200_000L      // 2027-01-02T12:00Z
        val dec20 = 1_797_768_000_000L     // 2026-12-20T12:00Z
        val jan2Last = 1_767_355_200_000L  // 2026-01-02T12:00Z
        // From early January, a December date belongs to last year.
        assertEquals("Dec 20, 2026", ThreadTime.relative(dec20, jan2, zone, Locale.US, true))
        // Later the same year the earlier date needs no year.
        assertEquals("Jan 2", ThreadTime.relative(jan2Last, dec20, zone, Locale.US, true))
    }

    @Test
    fun theWeekdayStopsAtSevenDays() {
        assertEquals("Wed", ThreadTime.relative(now - 6 * day, now, zone, Locale.US, true))
        assertEquals("Sep 1", ThreadTime.relative(now - 7 * day, now, zone, Locale.US, true))
        assertEquals("This week", ThreadTime.dayGroup(now - 6 * day, now, zone))
        assertEquals("Earlier", ThreadTime.dayGroup(now - 7 * day, now, zone))
    }

    @Test
    fun aFarFutureTimeShowsItsDateNotToday() {
        assertEquals("Sep 11", ThreadTime.relative(now + 3 * day, now, zone, Locale.US, true))
        assertEquals("Sep 8, 2027", ThreadTime.relative(now + 365 * day, now, zone, Locale.US, true))
        // Up to a day ahead is clock skew and still reads as a time.
        assertEquals("21:00", ThreadTime.relative(now + 9 * hour, now, zone, Locale.US, true))
        assertEquals("Upcoming", ThreadTime.dayGroup(now + 3 * day, now, zone))
        assertEquals("Today", ThreadTime.dayGroup(now + hour, now, zone))
    }

    @Test
    fun neverAnIsoDate() {
        listOf(0L, day, 30 * day, 400 * day, 4_000 * day).forEach { ago ->
            assertFalse(Regex("\\d{4}-\\d{2}-\\d{2}").containsMatchIn(ThreadTime.relative(now - ago, now, zone, Locale.US, true)))
        }
    }

    @Test
    fun dayGroups() {
        assertEquals("Earlier", ThreadTime.dayGroup(0L, now, zone))
        assertEquals("Today", ThreadTime.dayGroup(now - hour, now, zone))
        assertEquals("Yesterday", ThreadTime.dayGroup(now - day, now, zone))
        assertEquals("This week", ThreadTime.dayGroup(now - 5 * day, now, zone))
        assertEquals("Earlier", ThreadTime.dayGroup(now - 400 * day, now, zone))
    }
}
