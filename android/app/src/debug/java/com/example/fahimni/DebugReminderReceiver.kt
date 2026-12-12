package com.example.fahimni

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Calendar

/**
 * DEBUG BUILD ONLY (this file is in src/debug, so it is not in the release build).
 * Fires a deadline reminder one minute after the broadcast, through the real alarm and notification path:
 *
 *   adb shell am broadcast -n com.example.fahimni/.DebugReminderReceiver
 *
 * It uses the newest saved paper that has a record. If there is none, it makes a fake record
 * ("paper_debug": STEG, 12,500, deadline in 3 days) so the notification can be tried without a scan.
 */
class DebugReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                val papers = WaitingPapers(app)
                val paper = papers.records().firstOrNull() ?: run {
                    val soon = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, 3) }
                    val date = "%d/%d/%d".format(
                        soon.get(Calendar.DAY_OF_MONTH), soon.get(Calendar.MONTH) + 1, soon.get(Calendar.YEAR),
                    )
                    SavedPaper(
                        "paper_debug", "utility_bill", "STEG", "12,500", date, "", emptyList(),
                        System.currentTimeMillis(), reminder = true,
                    ).also { papers.saveRecord(it) }
                }
                ReminderScheduler.scheduleAt(
                    app, paper.id, ReminderKind.DEBUG, System.currentTimeMillis() + 60_000L,
                )
            } finally {
                pending.finish()
            }
        }.start()
    }
}
