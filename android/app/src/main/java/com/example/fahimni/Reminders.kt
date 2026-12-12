package com.example.fahimni

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.TimeZone

// ---------------------------------------------------------------------------------------------
// Deadline reminders, on the phone only: AlarmManager.setAndAllowWhileIdle (no exact alarms) and a
// BroadcastReceiver that posts the notification. Nothing about a paper is ever logged.
// ---------------------------------------------------------------------------------------------

/** "الستاغ" / "الصوناد". */
fun Context.issuerName(issuer: Issuer): String =
    getString(if (issuer == Issuer.STEG) R.string.issuer_steg else R.string.issuer_sonede)

/** "20 ديسمبر 2026". */
fun Context.spokenDeadline(deadline: Deadline): String =
    "${deadline.day} ${resources.getStringArray(R.array.months)[deadline.month - 1]} ${deadline.year}"

/** True if the phone may show notifications (Android 13+: the permission; and not switched off in the settings). */
fun Context.canNotify(): Boolean =
    (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED) && NotificationManagerCompat.from(this).areNotificationsEnabled()

object ReminderScheduler {
    const val ACTION_FIRE = "com.example.fahimni.REMINDER"
    const val EXTRA_ID = "paper_id"

    /** Schedules every reminder of [meta] that is still in the future. Returns how many were set. */
    fun schedule(
        context: Context,
        meta: SavedPaperMeta,
        nowMillis: Long = System.currentTimeMillis(),
        zone: TimeZone = TimeZone.getDefault(),
    ): Int {
        val d = meta.deadline
        val slots = ReminderTimes.slots(d.year, d.month, d.day, nowMillis, zone)
        slots.forEach { scheduleAt(context, meta.id, it.kind, it.atMillis) }
        return slots.size
    }

    /** Inexact on purpose (no exact-alarm permission): it may come a little late, and also in Doze. */
    fun scheduleAt(context: Context, id: String, kind: ReminderKind, atMillis: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pendingIntent(context, id, kind, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
    }

    /** Cancels every reminder of paper [id]. */
    fun cancel(context: Context, id: String) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        for (kind in ReminderKind.entries) {
            val pending = pendingIntent(context, id, kind, PendingIntent.FLAG_NO_CREATE) ?: continue
            alarms.cancel(pending)
            pending.cancel()
        }
    }

    /** After a restart or an update the alarms are gone: set them again from the saved papers. */
    fun rescheduleAll(context: Context, papers: List<SavedPaperMeta>) {
        for (meta in papers) {
            cancel(context, meta.id)
            schedule(context, meta)
        }
    }

    private fun pendingIntent(context: Context, id: String, kind: ReminderKind, flag: Int): PendingIntent? {
        val intent = Intent(context, ReminderReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("fahimni://reminder/$id/${kind.code}"))  // makes every alarm distinct
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(context, requestCode(id, kind), intent, flag or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun requestCode(id: String, kind: ReminderKind) = 31 * id.hashCode() + kind.code
}

/** Fires at the reminder time: posts the notification if the paper still exists. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(ReminderScheduler.EXTRA_ID) ?: return
        val app = context.applicationContext
        val meta = WaitingPapers(app).loadMeta(id) ?: return  // deleted since: nothing to say
        ReminderNotifier.show(app, meta)
    }
}

/** After a restart or an app update: schedule the reminders again. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                ReminderScheduler.rescheduleAll(app, WaitingPapers(app).allMeta())
            } finally {
                pending.finish()
            }
        }.start()
    }
}

object ReminderNotifier {
    private const val CHANNEL_ID = "deadline_reminders"
    const val ACTION_OPEN_PAPER = "com.example.fahimni.OPEN_PAPER"
    const val EXTRA_PAPER_ID = "paper_id"

    /**
     * The lock screen shows the public version: only that a paper is waiting, no issuer, no amount, no date.
     * After unlocking, the full version shows the issuer and the deadline. Tapping it opens the app.
     */
    @SuppressLint("MissingPermission")  // canNotify() checks it
    fun show(context: Context, meta: SavedPaperMeta) {
        if (!context.canNotify()) return
        createChannel(context)
        val publicText = context.getString(R.string.reminder_public_text)
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(publicText)
            .build()
        val title = meta.issuer?.let { context.getString(R.string.reminder_title_issuer, context.issuerName(it)) }
            ?: context.getString(R.string.reminder_title)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.reminder_text, context.spokenDeadline(meta.deadline)))
            .setTicker(publicText)  // TalkBack announces the ticker: the generic sentence, in Arabic
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(openPaper(context, meta.id))
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(meta.id.hashCode(), notification)
    }

    private fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID, context.getString(R.string.reminder_channel), NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.reminder_channel_description)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun openPaper(context: Context, id: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_PAPER)
            .setData(Uri.parse("fahimni://paper/$id"))
            .putExtra(EXTRA_PAPER_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context, id.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
