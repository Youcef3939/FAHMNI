package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone

/** Expected instants come from java.time (an independent route from the Calendar code under test). */
class ReminderTimesTest {

    private val tunis = TimeZone.getTimeZone("Africa/Tunis")  // UTC+1, no daylight saving
    private val utc = TimeZone.getTimeZone("UTC")
    private val paris = TimeZone.getTimeZone("Europe/Paris")

    private fun at(zone: String, y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0, s: Int = 0, nano: Int = 0) =
        ZonedDateTime.of(y, m, d, h, min, s, nano, ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun slots(y: Int, m: Int, d: Int, now: Long, zone: TimeZone) = ReminderTimes.slots(y, m, d, now, zone)

    private fun kinds(list: List<ReminderSlot>) = list.map { it.kind }

    // ---- 3 days before and 1 day before, at 09:00 local -----------------------------------------

    @Test
    fun a_far_deadline_gets_both_reminders_at_nine_local() {
        val result = slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 10, 12), tunis)
        assertEquals(listOf(ReminderKind.THREE_DAYS, ReminderKind.ONE_DAY), kinds(result))
        assertEquals(at("Africa/Tunis", 2026, 12, 17, 9), result[0].atMillis)
        assertEquals(at("Africa/Tunis", 2026, 12, 19, 9), result[1].atMillis)
    }

    @Test
    fun a_reminder_that_is_already_past_is_skipped() {
        // Two days before: the 3-day reminder is past, the 1-day one is still ahead.
        val result = slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 18, 12), tunis)
        assertEquals(listOf(ReminderKind.ONE_DAY), kinds(result))
        assertEquals(at("Africa/Tunis", 2026, 12, 19, 9), result[0].atMillis)
    }

    @Test
    fun the_boundary_is_strict_a_reminder_at_this_very_millisecond_is_past() {
        val threeDays = at("Africa/Tunis", 2026, 12, 17, 9)
        assertEquals(
            listOf(ReminderKind.ONE_DAY),
            kinds(slots(2026, 12, 20, threeDays, tunis)),
        )
        assertEquals(
            listOf(ReminderKind.THREE_DAYS, ReminderKind.ONE_DAY),
            kinds(slots(2026, 12, 20, threeDays - 1, tunis)),
        )
    }

    // ---- A deadline within one day: one reminder at the next 09:00 ---------------------------------

    @Test
    fun a_deadline_tomorrow_seen_after_nine_gets_one_reminder_the_next_morning() {
        val result = slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 19, 10), tunis)
        assertEquals(listOf(ReminderKind.NEXT_MORNING), kinds(result))
        assertEquals(at("Africa/Tunis", 2026, 12, 20, 9), result[0].atMillis)
    }

    @Test
    fun a_deadline_tomorrow_seen_before_nine_still_gets_the_one_day_reminder() {
        val result = slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 19, 8, 59), tunis)
        assertEquals(listOf(ReminderKind.ONE_DAY), kinds(result))
    }

    @Test
    fun a_deadline_today_seen_before_nine_gets_one_reminder_this_morning() {
        val result = slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 20, 7), tunis)
        assertEquals(listOf(ReminderKind.NEXT_MORNING), kinds(result))
        assertEquals(at("Africa/Tunis", 2026, 12, 20, 9), result[0].atMillis)
    }

    @Test
    fun nothing_is_scheduled_when_the_next_nine_is_after_the_deadline_day() {
        // Exactly 09:00 on the deadline day, and later that day: the next 09:00 is tomorrow, too late.
        assertTrue(slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 20, 9), tunis).isEmpty())
        assertTrue(slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 20, 15), tunis).isEmpty())
    }

    @Test
    fun a_deadline_in_the_past_gets_nothing() {
        assertTrue(slots(2026, 12, 20, at("Africa/Tunis", 2026, 12, 21, 8), tunis).isEmpty())
        assertTrue(slots(2025, 1, 5, at("Africa/Tunis", 2026, 12, 21, 8), tunis).isEmpty())
    }

    @Test
    fun a_date_that_does_not_exist_gets_nothing() {
        val now = at("Africa/Tunis", 2026, 1, 1)
        assertTrue(slots(2026, 2, 31, now, tunis).isEmpty())  // not 3 March
        assertTrue(slots(2026, 13, 1, now, tunis).isEmpty())
        assertTrue(slots(2027, 2, 29, now, tunis).isEmpty())  // 2027 is not a leap year
    }

    // ---- Calendar edges ---------------------------------------------------------------------------

    @Test
    fun the_reminders_cross_a_month_and_a_year() {
        val result = slots(2027, 1, 2, at("Africa/Tunis", 2026, 12, 1), tunis)
        assertEquals(at("Africa/Tunis", 2026, 12, 30, 9), result[0].atMillis)
        assertEquals(at("Africa/Tunis", 2027, 1, 1, 9), result[1].atMillis)
    }

    @Test
    fun the_reminders_cross_a_leap_day() {
        val result = slots(2028, 3, 1, at("Africa/Tunis", 2028, 2, 1), tunis)
        assertEquals(at("Africa/Tunis", 2028, 2, 27, 9), result[0].atMillis)
        assertEquals(at("Africa/Tunis", 2028, 2, 29, 9), result[1].atMillis)
    }

    // ---- Time zones -------------------------------------------------------------------------------

    @Test
    fun nine_is_local_time_so_the_same_deadline_gives_different_instants_per_zone() {
        val now = at("UTC", 2026, 12, 1)
        val inTunis = slots(2026, 12, 20, now, tunis)[0].atMillis
        val inUtc = slots(2026, 12, 20, now, utc)[0].atMillis
        assertEquals(at("Africa/Tunis", 2026, 12, 17, 9), inTunis)
        assertEquals(at("UTC", 2026, 12, 17, 9), inUtc)
        assertEquals(3_600_000L, inUtc - inTunis)  // Tunis is one hour ahead: its 09:00 comes first
    }

    @Test
    fun the_zone_decides_whether_a_reminder_is_already_past() {
        val now = at("UTC", 2026, 12, 17, 8, 30)  // 09:30 in Tunis, 08:30 in UTC
        assertEquals(listOf(ReminderKind.ONE_DAY), kinds(slots(2026, 12, 20, now, tunis)))
        assertEquals(listOf(ReminderKind.THREE_DAYS, ReminderKind.ONE_DAY), kinds(slots(2026, 12, 20, now, utc)))
    }

    @Test
    fun nine_stays_nine_local_across_a_daylight_saving_change() {
        // Paris moves to summer time on 29 March 2026, between the two reminders.
        val result = slots(2026, 3, 30, at("Europe/Paris", 2026, 3, 1), paris)
        assertEquals(at("Europe/Paris", 2026, 3, 27, 9), result[0].atMillis)  // 08:00 UTC (winter)
        assertEquals(at("Europe/Paris", 2026, 3, 29, 9), result[1].atMillis)  // 07:00 UTC (summer)
        assertEquals(at("UTC", 2026, 3, 27, 8), result[0].atMillis)
        assertEquals(at("UTC", 2026, 3, 29, 7), result[1].atMillis)
    }

    // ---- Overdue ----------------------------------------------------------------------------------

    @Test
    fun a_deadline_before_today_is_overdue() {
        val now = at("Africa/Tunis", 2026, 12, 20, 0, 0, 1)
        assertTrue(ReminderTimes.isOverdue(2026, 12, 19, now, tunis))
        assertTrue(ReminderTimes.isOverdue(2026, 11, 30, now, tunis))
        assertTrue(ReminderTimes.isOverdue(2025, 12, 31, now, tunis))
    }

    @Test
    fun the_deadline_day_itself_and_later_are_not_overdue() {
        assertFalse(ReminderTimes.isOverdue(2026, 12, 20, at("Africa/Tunis", 2026, 12, 20, 0, 0, 0), tunis))
        assertFalse(ReminderTimes.isOverdue(2026, 12, 20, at("Africa/Tunis", 2026, 12, 20, 23, 59, 59, 999_000_000), tunis))
        assertFalse(ReminderTimes.isOverdue(2026, 12, 21, at("Africa/Tunis", 2026, 12, 20, 12), tunis))
        assertFalse(ReminderTimes.isOverdue(2027, 1, 1, at("Africa/Tunis", 2026, 12, 20, 12), tunis))
    }

    @Test
    fun it_becomes_overdue_at_local_midnight() {
        val midnight = at("Africa/Tunis", 2026, 12, 21)
        assertFalse(ReminderTimes.isOverdue(2026, 12, 20, midnight - 1, tunis))
        assertTrue(ReminderTimes.isOverdue(2026, 12, 20, midnight, tunis))
    }

    @Test
    fun overdue_depends_on_the_time_zone() {
        val now = at("UTC", 2026, 12, 20, 23, 30)  // still the 20th in UTC, already the 21st in Tunis
        assertFalse(ReminderTimes.isOverdue(2026, 12, 20, now, utc))
        assertTrue(ReminderTimes.isOverdue(2026, 12, 20, now, tunis))
    }
}
