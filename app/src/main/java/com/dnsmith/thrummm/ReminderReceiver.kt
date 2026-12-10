// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.service.notification.StatusBarNotification

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.data?.getQueryParameter("key") ?: return
        val settings = RuleSettings(context)
        val rule = settings.rules.firstOrNull { it.id == intent.getStringExtra("rule") && it.enabled }
        if (settings.paused || rule?.effect != Effect.REMIND) return
        val original = VibeListenerService.findActive(key) ?: return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Rule reminders", NotificationManager.IMPORTANCE_DEFAULT))
        val note = original.notification
        val title = reminderAppLabel(context, original.packageName)
        val preview = note.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val opener = note.contentIntent ?: PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val reminder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Reminder · $title")
            .setContentText(preview.ifBlank { "Notification still in your shade" })
            .setContentIntent(opener)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        manager.notify(key, REMINDER_ID, reminder)
    }

    companion object {
        private const val CHANNEL = "rule_reminders"
        private const val REMINDER_ID = 1

        fun schedule(context: Context, key: String, rule: Rule): Boolean {
            if (!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) return false
            if (pending(context, key, PendingIntent.FLAG_NO_CREATE) != null) return true
            val alarm = pending(context, key, 0, rule.id) ?: return false
            context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + rule.minutes.coerceAtLeast(1) * 60_000L,
                alarm,
            )
            return true
        }

        fun cancel(context: Context, key: String) {
            pending(context, key, PendingIntent.FLAG_NO_CREATE)?.let {
                context.getSystemService(AlarmManager::class.java).cancel(it)
                it.cancel()
            }
            context.getSystemService(NotificationManager::class.java).cancel(key, REMINDER_ID)
        }

        private fun pending(context: Context, key: String, mode: Int, ruleId: String? = null): PendingIntent? =
            PendingIntent.getBroadcast(context, 0, Intent(context, ReminderReceiver::class.java).apply {
                data = Uri.Builder().scheme("stillbell").authority("reminder").appendQueryParameter("key", key).build()
                putExtra("rule", ruleId)
            }, mode or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
    }
}

fun reminderAppLabel(context: Context, pkg: String): String = runCatching {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
}.getOrDefault(pkg)
