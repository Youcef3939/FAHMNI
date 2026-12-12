package com.example.fahimni

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

// ---------------------------------------------------------------------------------------------
// Deadline reminders: the time computation. Plain Kotlin (no Android classes), unit-tested.
// java.util.Calendar on purpose: minSdk is 24, and java.time would need a desugaring dependency.
// Nothing here is ever logged.
// ---------------------------------------------------------------------------------------------

/** Which reminder of a paper. The code is part of the alarm's identity. */
enum class ReminderKind(val code: Int) {
    THREE_DAYS(0),

    ONE_DAY(1),

    /** The deadline is too close for the two above: the next 09:00, if it is not after the deadline day. */
    NEXT_MORNING(2),

    /** Debug builds only: fired one minute after the request. */
    DEBUG(3),
}

class ReminderSlot(val kind: ReminderKind, val atMillis: Long)

object ReminderTimes {
    const val MORNING_HOUR = 9

    /**
     * The reminders of a paper whose deadline is [year]-[month]-[day], at 09:00 in [zone]:
     * 3 days before and 1 day before, each only if it is still in the future at [nowMillis].
     * If neither is left (the deadline is today or tomorrow), one at the next 09:00 after [nowMillis],
     * but only if that is on or before the morning of the deadline day: a reminder after the deadline
     * is useless. An empty list means "nothing to remind" (deadline past, or not a real date).
     */
    fun slots(year: Int, month: Int, day: Int, nowMillis: Long, zone: TimeZone): List<ReminderSlot> {
        val deadlineMorning = morning(year, month, day, zone, 0) ?: return emptyList()
        val result = mutableListOf<ReminderSlot>()
        for ((kind, daysBefore) in listOf(ReminderKind.THREE_DAYS to 3, ReminderKind.ONE_DAY to 1)) {
            val at = morning(year, month, day, zone, -daysBefore) ?: continue
            if (at > nowMillis) result += ReminderSlot(kind, at)
        }
        if (result.isEmpty()) {
            val next = nextMorning(nowMillis, zone)
            if (next <= deadlineMorning) result += ReminderSlot(ReminderKind.NEXT_MORNING, next)
        }
        return result
    }

    /** True when the deadline day is before today's date in [zone]. The deadline day itself is not overdue. */
    fun isOverdue(year: Int, month: Int, day: Int, nowMillis: Long, zone: TimeZone): Boolean {
        val today = GregorianCalendar(zone).apply { timeInMillis = nowMillis }
        val todayKey = today.get(Calendar.YEAR) * 10_000 + (today.get(Calendar.MONTH) + 1) * 100 +
            today.get(Calendar.DAY_OF_MONTH)
        return year * 10_000 + month * 100 + day < todayKey
    }

    /** 09:00 on the given local date, shifted by [plusDays] calendar days. Null if the date does not exist. */
    private fun morning(year: Int, month: Int, day: Int, zone: TimeZone, plusDays: Int): Long? = try {
        GregorianCalendar(zone).apply {
            isLenient = false  // 31/02 is an error, not 3 March
            clear()
            set(year, month - 1, day, MORNING_HOUR, 0, 0)
            add(Calendar.DAY_OF_MONTH, plusDays)
        }.timeInMillis
    } catch (_: IllegalArgumentException) {
        null
    }

    /** The first 09:00 (local) strictly after [nowMillis]. */
    private fun nextMorning(nowMillis: Long, zone: TimeZone): Long {
        val c = GregorianCalendar(zone).apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, MORNING_HOUR)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (c.timeInMillis <= nowMillis) c.add(Calendar.DAY_OF_MONTH, 1)
        return c.timeInMillis
    }
}
