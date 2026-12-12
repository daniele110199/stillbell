// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import app.stillbell.tasks.TasksModule
import java.time.LocalTime

class VibeListenerService : NotificationListenerService() {

    private val lastBuzz = HashMap<String, Long>()
    private val recent = HashMap<String, Pair<Int, Long>>()
    private val cooldowns = HashMap<Triple<Rule, String, String>, Long>()
    private val reminders = HashSet<String>()
    private val settings by lazy { RuleSettings(this) }
    private val history by lazy { NotificationLog.get(this) }
    private val ruleListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == RuleSettings.KEY_PAUSED) updateCallWatch()
    }
    private var callCallback: CallCallback? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_CALL_LOOP) updateCallWatch()
    }

    override fun onListenerConnected() {
        connected = this
        settings.register(ruleListener)
        Prefs(this).registerListener(prefsListener)
        updateCallWatch()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val note = sbn.notification
        if (note.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val now = System.currentTimeMillis()
        val title = note.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = (note.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: note.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()

        val pending = history.snoozedUntil(sbn.key)
        if (pending != null) {
            if (now + 2000 >= pending) {
                history.forgetSnooze(sbn.key)
                remember(sbn, title, body)
                record(sbn, title, body, now, "Returned")
            }
            return
        }
        if (!remember(sbn, title, body)) return

        val protected = !sbn.isClearable || note.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 ||
            note.category == Notification.CATEGORY_CALL || note.category == Notification.CATEGORY_ALARM ||
            note.fullScreenIntent != null
        val rule = if (settings.paused || protected) null else settings.rules
            .firstOrNull { it.matches(sbn.packageName, title, body, LocalTime.now()) }
        val outcome = if (rule != null) applyRule(rule, sbn, title, body, now) else {
            if (!settings.paused && !protected) legacyVibration(sbn)
            "Received"
        }
        record(sbn, title, body, now, outcome)
    }

    private fun remember(sbn: StatusBarNotification, title: String, body: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        val fingerprint = 31 * title.hashCode() + body.hashCode()
        val previous = recent[sbn.key]
        if (previous != null && previous.first == fingerprint && now - previous.second < DEBOUNCE_MS) return false
        recent[sbn.key] = fingerprint to now
        recent.entries.removeAll { now - it.value.second > DEBOUNCE_MS * 10 }
        return true
    }

    private fun record(sbn: StatusBarNotification, title: String, body: String, now: Long, outcome: String) {
        if (settings.historyEnabled) history.record(LogEntry(sbn.packageName, title, body, now, outcome))
    }

    private fun applyRule(rule: Rule, sbn: StatusBarNotification, title: String, body: String, now: Long): String {
        val length = rule.minutes.coerceAtLeast(1) * 60_000L
        return when (rule.effect) {
            Effect.KEEP -> "Kept"
            // The original notification always stays in the shade; Tasks only takes a copy.
            Effect.TASK -> {
                val thread = sbn.notification.shortcutId ?: title
                if (TasksModule.enqueue(this, sbn.key, sbn.packageName, title, body, thread, now)) StillbellApp.QUEUED_FOR_TASK
                else "Kept"
            }
            Effect.DISMISS -> {
                cancelNotification(sbn.key)
                "Dismissed"
            }
            Effect.COOLDOWN -> {
                val elapsed = SystemClock.elapsedRealtime()
                cooldowns.entries.removeAll { elapsed >= it.value }
                val thread = if (rule.conversation) sbn.notification.shortcutId ?: title else ""
                val bucket = Triple(rule, sbn.packageName, thread)
                if (bucket in cooldowns) {
                    cancelNotification(sbn.key)
                    "Dismissed"
                } else {
                    cooldowns[bucket] = elapsed + length
                    "Kept"
                }
            }
            Effect.SNOOZE, Effect.BATCH -> {
                val delay = if (rule.effect == Effect.BATCH) {
                    val clock = LocalTime.now()
                    val sinceMidnight = clock.toNanoOfDay() / 1_000_000L
                    length - sinceMidnight % length
                } else length
                history.trackSnooze(sbn.key, now + delay)
                snoozeNotification(sbn.key, delay)
                if (rule.effect == Effect.BATCH) "Batched" else "Snoozed"
            }
            Effect.REMIND -> {
                if (sbn.key in reminders || ReminderReceiver.schedule(this, sbn.key, rule)) {
                    reminders.add(sbn.key)
                    "Reminder set"
                } else "Received"
            }
            Effect.VIBRATE -> if (isMuted()) "Kept" else {
                Buzzer.vibrate(this, rule.vibrationTimings(), rule.strength)
                "Vibrated"
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap, reason: Int) {
        if (sbn.packageName == packageName) return
        if (reason != REASON_SNOOZED) {
            history.forgetSnooze(sbn.key)
            reminders.remove(sbn.key)
            ReminderReceiver.cancel(this, sbn.key)
        }
        // Keep the short dedupe window so immediate reposts do not loop.
    }

    private fun legacyVibration(sbn: StatusBarNotification) {
        val prefs = Prefs(this)
        if (sbn.packageName !in prefs.selectedPackages) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lastBuzz) {
            val prev = lastBuzz[sbn.key]
            if (prev != null && now - prev < DEBOUNCE_MS) return
            lastBuzz[sbn.key] = now
            lastBuzz.entries.removeAll { now - it.value > DEBOUNCE_MS * 10 }
        }

        if (isMuted()) return

        Log.d(TAG, "Buzzing for ${sbn.packageName} (${sbn.key})")
        Buzzer.vibrate(this, prefs.notificationTimings(sbn.packageName))
    }

    private fun isMuted(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return true
        val am = getSystemService(AudioManager::class.java)
        return am.ringerMode == AudioManager.RINGER_MODE_SILENT
    }

    /** Watches call state only while the loop is enabled and READ_PHONE_STATE is granted. */
    private fun updateCallWatch() {
        val want = !settings.paused && Prefs(this).callLoop &&
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val tm = getSystemService(TelephonyManager::class.java) ?: return
        if (want && callCallback == null) {
            callCallback = CallCallback().also { tm.registerTelephonyCallback(mainExecutor, it) }
        } else if (!want) {
            callCallback?.let(tm::unregisterTelephonyCallback)
            callCallback = null
            Buzzer.stopLoop(this)
        }
    }

    private inner class CallCallback : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            if (state == TelephonyManager.CALL_STATE_RINGING && shouldVibrateForCall()) {
                Log.d(TAG, "Call ringing: starting loop")
                Buzzer.startLoop(this@VibeListenerService, Prefs(this@VibeListenerService).callTimings())
            } else if (state != TelephonyManager.CALL_STATE_RINGING) {
                Buzzer.stopLoop(this@VibeListenerService)
            }
        }
    }

    // Mirrors when the system itself would vibrate for a call: always in vibrate
    // mode, in ring mode only if "vibrate for calls" is on, never in silent or DND.
    private fun shouldVibrateForCall(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return false
        return when (getSystemService(AudioManager::class.java).ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> true
            AudioManager.RINGER_MODE_NORMAL ->
                Settings.System.getInt(contentResolver, Settings.System.VIBRATE_WHEN_RINGING, 0) == 1
            else -> false
        }
    }

    override fun onListenerDisconnected() {
        release()
        requestRebind(ComponentName(this, VibeListenerService::class.java))
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun release() {
        if (connected === this) connected = null
        settings.unregister(ruleListener)
        Prefs(this).unregisterListener(prefsListener)
        callCallback?.let { getSystemService(TelephonyManager::class.java)?.unregisterTelephonyCallback(it) }
        callCallback = null
        Buzzer.stopLoop(this)
    }

    companion object {
        private var connected: VibeListenerService? = null

        fun findActive(key: String): StatusBarNotification? =
            connected?.getActiveNotifications(arrayOf(key))?.firstOrNull()

        private const val TAG = "Thrummm"
        private const val DEBOUNCE_MS = 2000L
    }
}
