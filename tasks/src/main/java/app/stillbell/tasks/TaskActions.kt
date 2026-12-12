// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.text.format.DateFormat
import org.json.JSONObject
import java.util.Date

/** The model's snooze plan as stored with a task. */
data class SnoozePlan(val allowed: Boolean, val options: List<SnoozeOption>, val latest: Long?) {
    companion object {
        fun decode(json: String): SnoozePlan = runCatching {
            val plan = JSONObject(json)
            val options = plan.optJSONArray("options")
            SnoozePlan(
                allowed = plan.optBoolean("allowed"),
                options = List(options?.length() ?: 0) { i ->
                    val option = options!!.getJSONObject(i)
                    SnoozeOption(option.optString("label"), option.getLong("at"))
                },
                latest = if (plan.isNull("latest")) null else plan.optLong("latest"),
            )
        }.getOrDefault(SnoozePlan(false, emptyList(), null))
    }
}

/**
 * Everything that happens to a task after the agent creates it: reminder and deadline alarms,
 * the reminder notification with Done, Snooze and Dismiss, and the same actions from the app.
 */
object TaskActions {
    const val MAX_SNOOZES = 3
    private const val CHANNEL = "task_reminders"
    private const val NOTIFICATION_TAG = "stillbell_task"
    private const val FALLBACK_SNOOZE = 60 * 60_000L
    private const val MIN_GAP = 60_000L

    /** Extra on the launch intent that opens the Tasks tab. */
    const val EXTRA_OPEN = "app.stillbell.tasks.OPEN"

    /**
     * The next snooze for [task], or null when snoozing isn't allowed any more: after
     * [MAX_SNOOZES], past the plan's latest time, or when the model said no. Uses the model's
     * next future option; if they've all gone by, +1 hour, capped at the latest time.
     */
    fun nextSnooze(task: Task, now: Long = System.currentTimeMillis()): SnoozeOption? {
        if (task.status != TaskStatus.OPEN && task.status != TaskStatus.SNOOZED) return null
        if (task.snoozeCount >= MAX_SNOOZES) return null
        val plan = SnoozePlan.decode(task.snoozePlan)
        if (!plan.allowed) return null
        val latest = listOfNotNull(plan.latest, task.deadline).minOrNull()
        if (latest != null && latest <= now + MIN_GAP) return null
        plan.options.firstOrNull { it.at > now + MIN_GAP && (latest == null || it.at <= latest) }?.let { return it }
        val fallback = now + FALLBACK_SNOOZE
        return if (latest != null && fallback > latest) SnoozeOption("Until ${shortTime(latest)}", latest)
        else SnoozeOption("+1 h", fallback)
    }

    fun snooze(context: Context, id: Long): Boolean {
        val store = TaskStore.get(context)
        val task = store.byId(id) ?: return false
        val next = nextSnooze(task) ?: return false
        store.setStatus(id, TaskStatus.SNOOZED, System.currentTimeMillis(), snoozedUntil = next.at, countSnooze = true)
        store.byId(id)?.let { schedule(context, it) }
        cancelNotification(context, id)
        return true
    }

    fun done(context: Context, id: Long) = close(context, id, TaskStatus.DONE)

    fun dismiss(context: Context, id: Long) = close(context, id, TaskStatus.DISMISSED)

    /** Undo for done (and passed): back to the list, without a new reminder. */
    fun reopen(context: Context, id: Long) {
        val store = TaskStore.get(context)
        store.setStatus(id, TaskStatus.OPEN, System.currentTimeMillis())
        store.byId(id)?.let { schedule(context, it) }
    }

    /** Undo for a swipe or menu action: puts the task back exactly as it was, alarms included. */
    fun restore(context: Context, before: Task) {
        val store = TaskStore.get(context)
        store.setStatus(before.id, before.status, System.currentTimeMillis(), snoozedUntil = before.snoozedUntil)
        store.byId(before.id)?.let { schedule(context, it) }
    }

    /**
     * After the model found an event for [id]: adds it to the calendar when the calendar setting
     * is on and the time is certain, or moves the event Stillbell added before. Guessed times
     * wait for the user's "Add to calendar".
     */
    fun autoAddEvent(context: Context, id: Long, sourceLabel: String) {
        val task = TaskStore.get(context).byId(id) ?: return
        val event = task.eventProposal ?: return
        if (!TaskCalendar.enabled(context)) return
        val linked = task.eventId?.takeIf { TaskCalendar.exists(context, it) }
        when {
            linked != null -> if (task.eventOwned && event.certain) TaskCalendar.update(context, linked, event, eventNotes(task, sourceLabel))
            event.certain -> addEvent(context, id, sourceLabel)
        }
    }

    /** Adds the task's event to the calendar now. Returns false without a permission or a calendar. */
    fun addEvent(context: Context, id: Long, sourceLabel: String = ""): Boolean {
        val store = TaskStore.get(context)
        val task = store.byId(id) ?: return false
        val event = task.eventProposal ?: return false
        if (task.eventId != null && TaskCalendar.exists(context, task.eventId)) return true
        val (eventId, owned) = TaskCalendar.add(context, event, eventNotes(task, sourceLabel)) ?: return false
        store.setEvent(id, eventId, owned)
        return true
    }

    /** Deletes the event Stillbell added; an event that was already there is only unlinked. */
    fun removeEvent(context: Context, id: Long) {
        val store = TaskStore.get(context)
        val task = store.byId(id) ?: return
        val eventId = task.eventId ?: return
        if (task.eventOwned) TaskCalendar.remove(context, eventId)
        store.setEvent(id, null, false)
    }

    /** True when the task's event is in the calendar (checks, as the user may have deleted it). */
    fun inCalendar(context: Context, task: Task): Boolean = task.eventId != null && TaskCalendar.exists(context, task.eventId)

    private fun eventNotes(task: Task, sourceLabel: String): String = listOfNotNull(
        task.notes.takeIf { it.isNotBlank() },
        "Added by Stillbell" + if (sourceLabel.isNotBlank()) " from a $sourceLabel notification" else "",
    ).joinToString("\n\n")

    private fun close(context: Context, id: Long, status: TaskStatus) {
        TaskStore.get(context).setStatus(id, status, System.currentTimeMillis())
        cancel(context, id)
    }

    /** Marks tasks whose deadline went by as passed, and forgets old closed tasks. */
    fun sweep(context: Context) {
        val store = TaskStore.get(context)
        val now = System.currentTimeMillis()
        store.overdue(now).forEach { id ->
            store.setStatus(id, TaskStatus.PASSED, now)
            cancel(context, id)
        }
        store.cleanUp(now)
    }

    /** After a reboot or an app update, when Android has dropped every alarm. */
    fun rescheduleAll(context: Context) {
        sweep(context)
        TaskStore.get(context).scheduled().forEach { schedule(context, it) }
    }

    /**
     * Sets the alarms for one task: its reminder (or the end of its snooze) and its deadline.
     * A reminder that is already due fires right away.
     */
    fun schedule(context: Context, task: Task) {
        cancelAlarms(context, task.id)
        val now = System.currentTimeMillis()
        val wake = when (task.status) {
            TaskStatus.SNOOZED -> task.snoozedUntil ?: now
            TaskStatus.OPEN -> task.remindAt
            else -> null
        }
        val deadline = task.deadline
        if (wake != null && (deadline == null || wake < deadline)) setAlarm(context, task.id, "remind", maxOf(wake, now + 1000))
        if (deadline != null && (task.status == TaskStatus.OPEN || task.status == TaskStatus.SNOOZED)) {
            setAlarm(context, task.id, "deadline", maxOf(deadline, now + 1000))
        }
    }

    fun cancel(context: Context, id: Long) {
        cancelAlarms(context, id)
        cancelNotification(context, id)
    }

    internal fun handle(context: Context, id: Long, kind: String) {
        val store = TaskStore.get(context)
        when (kind) {
            "remind" -> {
                val task = store.byId(id) ?: return
                val now = System.currentTimeMillis()
                when (task.status) {
                    TaskStatus.SNOOZED -> store.setStatus(id, TaskStatus.OPEN, now)
                    TaskStatus.OPEN -> store.clearReminder(id)
                    else -> return
                }
                store.byId(id)?.let { notify(context, it) }
            }
            "deadline" -> sweep(context)
            "done" -> done(context, id)
            "dismiss" -> dismiss(context, id)
            "snooze" -> if (!snooze(context, id)) store.byId(id)?.let { notify(context, it) }
            "calendar" -> {
                addEvent(context, id)
                store.byId(id)?.let { notify(context, it, quiet = true) }
            }
        }
    }

    private fun notify(context: Context, task: Task, quiet: Boolean = false) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Task reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Reminders for tasks made from your notifications"
            },
        )
        val text = listOfNotNull(
            task.deadline?.let { "Due ${DateFormat.getMediumDateFormat(context).format(Date(it))} ${DateFormat.getTimeFormat(context).format(Date(it))}" },
            task.notes.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.putExtra(EXTRA_OPEN, true)
            ?.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_task_notification)
            .setContentTitle(task.title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setOnlyAlertOnce(quiet)
        // Android shows three buttons, so Dismiss gives way to the task's own actions; it stays
        // in the app, as a left swipe.
        val actions = buildList {
            add(action(context, task.id, "done", "Done"))
            if (task.assistantRequest.isNotEmpty()) add(askAction(context, task))
            val event = task.eventProposal
            if (event != null && !inCalendar(context, task)) add(calendarAction(context, task, event))
            nextSnooze(task)?.let { add(action(context, task.id, "snooze", "Snooze · ${it.label}")) }
            add(action(context, task.id, "dismiss", "Dismiss"))
        }
        actions.take(3).forEach(builder::addAction)
        if (open != null) {
            builder.setContentIntent(PendingIntent.getActivity(
                context, task.id.toInt(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ))
        }
        manager.notify(NOTIFICATION_TAG, task.id.toInt(), builder.build())
    }

    private fun action(context: Context, id: Long, kind: String, label: String) =
        Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_task_notification), label, pending(context, id, kind, 0)!!,
        ).build()

    private fun askAction(context: Context, task: Task): Notification.Action {
        val label = "Ask ${TasksModule.assistant(context).label}"
        val intent = PendingIntent.getActivity(
            context, task.id.toInt(), Assistant.handoffIntent(context, task.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_task_notification), label, intent).build()
    }

    /** With the permission the event is added in the background; without it the calendar app opens. */
    private fun calendarAction(context: Context, task: Task, event: ProposedEvent): Notification.Action {
        val intent = if (TaskCalendar.permitted(context)) pending(context, task.id, "calendar", 0)!!
        else PendingIntent.getActivity(
            context, task.id.toInt(), TaskCalendar.insertIntent(event, task.notes),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_task_notification), "Add to calendar", intent).build()
    }

    private fun cancelNotification(context: Context, id: Long) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_TAG, id.toInt())
    }

    private fun setAlarm(context: Context, id: Long, kind: String, at: Long) {
        val alarm = pending(context, id, kind, 0) ?: return
        context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm)
    }

    private fun cancelAlarms(context: Context, id: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        listOf("remind", "deadline").forEach { kind ->
            pending(context, id, kind, PendingIntent.FLAG_NO_CREATE)?.let {
                alarms.cancel(it)
                it.cancel()
            }
        }
    }

    private fun pending(context: Context, id: Long, kind: String, mode: Int): PendingIntent? =
        PendingIntent.getBroadcast(context, 0, Intent(context, TaskReceiver::class.java).apply {
            data = Uri.Builder().scheme("stillbell").authority("task").appendPath(id.toString()).appendPath(kind).build()
        }, mode or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun shortTime(time: Long): String =
        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(Date(time))
}

/** Reminder and deadline alarms, and the buttons on reminder notifications. */
class TaskReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val segments = intent.data?.pathSegments ?: return
        val id = segments.getOrNull(0)?.toLongOrNull() ?: return
        val kind = segments.getOrNull(1) ?: return
        val result = goAsync()
        Thread {
            try {
                TaskActions.handle(context.applicationContext, id, kind)
            } finally {
                result.finish()
            }
        }.start()
    }
}

/** Android drops alarms on reboot and on app updates; this puts them back. */
class TaskBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val result = goAsync()
        Thread {
            try {
                TaskActions.rescheduleAll(context.applicationContext)
            } finally {
                result.finish()
            }
        }.start()
    }
}
