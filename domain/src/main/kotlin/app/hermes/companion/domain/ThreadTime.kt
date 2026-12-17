package app.hermes.companion.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * One time format for every list and the chat header, like a messaging app:
 * today `14:05` (or `2:05 PM`), the last week `Mon`, this year `Nov 24`, older `Nov 24, 2025`.
 * Never an ISO date. Pure function of (then, now, zone, locale, clock style).
 */
object ThreadTime {
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /**
     * [is24Hour] null follows the locale; the UI passes the phone's 12/24-hour setting.
     * A time up to a day ahead (clock skew) still reads as today; further ahead shows its date.
     */
    fun relative(
        epochMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        is24Hour: Boolean? = null,
    ): String {
        if (epochMs <= 0L) return ""
        val then = Instant.ofEpochMilli(epochMs).atZone(zone)
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val days = today.toEpochDay() - then.toLocalDate().toEpochDay()
        val farAhead = epochMs - nowMs > DAY_MS
        return when {
            !farAhead && days <= 0L -> clock(then, locale, is24Hour)
            !farAhead && days < 7L -> DateTimeFormatter.ofPattern("EEE", locale).format(then)
            then.year == today.year -> DateTimeFormatter.ofPattern("MMM d", locale).format(then)
            else -> DateTimeFormatter.ofPattern("MMM d, yyyy", locale).format(then)
        }
    }

    private fun clock(then: java.time.ZonedDateTime, locale: Locale, is24Hour: Boolean?): String = when (is24Hour) {
        true -> DateTimeFormatter.ofPattern("HH:mm", locale).format(then)
        false -> DateTimeFormatter.ofPattern("h:mm a", locale).format(then)
        null -> DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(then)
    }

    /** Group label for a time-sorted list: `Today` · `Yesterday` · `This week` · `Earlier` (`Upcoming` if far ahead). */
    fun dayGroup(epochMs: Long, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (epochMs <= 0L) return "Earlier"
        val then = LocalDate.ofInstant(Instant.ofEpochMilli(epochMs), zone)
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val days = today.toEpochDay() - then.toEpochDay()
        return when {
            epochMs - nowMs > DAY_MS -> "Upcoming"
            days <= 0L -> "Today"
            days == 1L -> "Yesterday"
            days < 7L -> "This week"
            else -> "Earlier"
        }
    }
}
