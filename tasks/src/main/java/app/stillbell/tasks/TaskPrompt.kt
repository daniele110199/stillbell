// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A snooze time the model suggested, with its label in the notification's language. */
data class SnoozeOption(val label: String, val at: Long)

/**
 * A calendar event the model found in a notification. [certain] is false when the date or time
 * is a guess; such events are only offered, never added on their own.
 */
data class ProposedEvent(
    val title: String,
    val start: Long,
    val end: Long?,
    val allDay: Boolean,
    val location: String,
    val certain: Boolean,
) {
    fun encode(): String = JSONObject()
        .put("title", title).put("start", start).put("end", end ?: JSONObject.NULL)
        .put("all_day", allDay).put("location", location).put("certain", certain)
        .toString()

    companion object {
        fun decode(json: String?): ProposedEvent? = if (json.isNullOrBlank()) null else runCatching {
            val o = JSONObject(json)
            ProposedEvent(
                o.getString("title"), o.getLong("start"), if (o.isNull("end")) null else o.getLong("end"),
                o.optBoolean("all_day"), o.optString("location"), o.optBoolean("certain"),
            )
        }.getOrNull()
    }
}

/** What the model decided for one queued notification. */
data class TaskDraft(
    val inboxId: Long,
    val isTask: Boolean,
    val language: String,
    val title: String,
    val notes: String,
    val deadline: Long?,
    val remindAt: Long?,
    val priority: String,
    val dedupeKey: String,
    val updatesTaskId: Long?,
    val snoozeAllowed: Boolean,
    val snoozeOptions: List<SnoozeOption>,
    val snoozeLatest: Long?,
    val event: ProposedEvent?,
    val assistantRequest: String,
)

/** A notification as the model sees it. */
internal data class PromptNotification(
    val inboxId: Long, val app: String, val title: String, val body: String, val conversation: String, val time: Long,
)

/** An open task the model may update instead of duplicating. */
internal data class PromptTask(val id: Long, val title: String, val dedupeKey: String, val deadline: Long?)

/**
 * The prompt and JSON schema shared by every provider. The schema uses the strictest style the
 * providers have in common: every field required, no extra fields, nullable values as type arrays.
 */
internal object TaskPrompt {
    const val MAX_SNOOZE_OPTIONS = 3

    fun system(zone: ZoneId, locale: Locale): String = """
        You turn phone notifications into to-do items for one person.

        Create a task only when a notification asks the user to do something, or reports a deadline, appointment, bill, delivery or similar that needs action. Ignore chatter, promotions, news, status updates and anything already done. Never create tasks from one-time codes or passwords.

        Return exactly one item per notification, with its inbox_id. If several notifications describe the same task (for example a burst of messages in one conversation), create the task once and return is_task=false for the others. If a notification changes an existing open task (for example a new date), set updates_task_id to that task's id instead of creating a new one.

        Write title, notes and snooze labels in the same language as the notification. If its language is unclear, use ${locale.getDisplayLanguage(Locale.ENGLISH)} (${locale.toLanguageTag()}). Keep titles short and actionable, starting with a verb, at most 60 characters. Notes say where the task came from and any useful detail, at most 200 characters.

        Timing. All times are ISO 8601 with a UTC offset; the user's time zone is ${zone.id}.
        - deadline: the moment after which doing the task no longer makes sense; null if it never expires.
        - remind_at: when the user should first be reminded, given the deadline and how long the task takes (for example the evening before a bill is due, or 90 minutes before an appointment). Null if no reminder is useful. Never in the past.
        - snooze.options: up to $MAX_SNOOZE_OPTIONS sensible times to postpone the reminder to, after remind_at and before the deadline, each with a short label such as "Tonight at 9".
        - snooze.latest: the last moment snoozing still makes sense; null if there is no limit.
        - snooze.allowed: false when putting it off would make the user miss it.

        priority is high for money, health, travel or hard deadlines within 48 hours; low for nice-to-haves; normal otherwise. dedupe_key is a short stable slug for the real-world task (for example "ubs-card-bill-2026-12"), so the same task gets the same key next time.

        event: set create=true when the task is an appointment, meeting, reservation, trip or other moment the user must be somewhere or online at a set time, so it belongs in their calendar. Bills, deliveries and to-dos are not events. Set create=false when the notification comes from a calendar app or is a reminder of an event that is surely already in the user's calendar (for example a calendar invitation they accepted). title is short, in the notification's language, without words like "reminder". start and end are ISO 8601 with offset; end may be null when unknown. all_day=true for events with a date but no time. time_certain=true only when the notification states the date and time explicitly or unambiguously ("tomorrow at 15:00" counts); false when you had to guess. location is an address or place name, or an empty string.

        assistant_request: the user also has an AI assistant (such as Claude or ChatGPT) connected to their Gmail, Google Calendar, Google Drive and GitHub. When that assistant could do useful work on the task, write the request the user would send it, ready to send: what happened (app, sender, date and the essential content of the notification) and what to do, for example "Draft a reply to Marco's email from today about Thursday's dinner, confirming 7 pm", "Find the invoice from Swisscom in Gmail and summarise what is due", or "Look at the failing GitHub Actions run in the stillbell repo and explain the error". Give search hints (sender, subject, repository) so the assistant can find the source. Ask for drafts, never for messages to be sent. Write it in the notification's language, at most 600 characters. Use an empty string when the assistant can't help, such as for appointments, deliveries or things only the user can do.

        For items with is_task=false, use empty strings, null times, normal priority, snooze.allowed=false, no options and event.create=false.
    """.trimIndent()

    fun user(
        now: ZonedDateTime, notifications: List<PromptNotification>, openTasks: List<PromptTask>, dismissedKeys: List<String>,
    ): String {
        val zone = now.zone
        val payload = JSONObject()
            .put("now", now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("weekday", now.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH))
            .put("notifications", JSONArray(notifications.map {
                JSONObject()
                    .put("inbox_id", it.inboxId)
                    .put("app", it.app)
                    .put("title", it.title)
                    .put("text", it.body)
                    .put("conversation", it.conversation)
                    .put("received", iso(it.time, zone))
            }))
            .put("open_tasks", JSONArray(openTasks.map {
                JSONObject().put("id", it.id).put("title", it.title).put("dedupe_key", it.dedupeKey)
                    .put("deadline", it.deadline?.let { time -> iso(time, zone) } ?: JSONObject.NULL)
            }))
            .put("recently_dismissed_keys", JSONArray(dismissedKeys))
        return "Turn these notifications into tasks.\n\n" + payload.toString(2)
    }

    val schema: JSONObject by lazy {
        val nullableTime = JSONObject().put("type", JSONArray().put("string").put("null"))
            .put("description", "ISO 8601 date-time with UTC offset, or null")
        val option = obj(
            "label" to JSONObject().put("type", "string"),
            "at" to JSONObject().put("type", "string").put("description", "ISO 8601 date-time with UTC offset"),
        )
        val snooze = obj(
            "allowed" to JSONObject().put("type", "boolean"),
            "options" to JSONObject().put("type", "array").put("items", option),
            "latest" to nullableTime,
        )
        val event = obj(
            "create" to JSONObject().put("type", "boolean"),
            "title" to JSONObject().put("type", "string"),
            "start" to nullableTime,
            "end" to nullableTime,
            "all_day" to JSONObject().put("type", "boolean"),
            "time_certain" to JSONObject().put("type", "boolean"),
            "location" to JSONObject().put("type", "string"),
        )
        val item = obj(
            "inbox_id" to JSONObject().put("type", "integer"),
            "is_task" to JSONObject().put("type", "boolean"),
            "language" to JSONObject().put("type", "string").put("description", "BCP 47 tag, e.g. en or it"),
            "title" to JSONObject().put("type", "string"),
            "notes" to JSONObject().put("type", "string"),
            "deadline" to nullableTime,
            "remind_at" to nullableTime,
            "priority" to JSONObject().put("type", "string").put("enum", JSONArray().put("low").put("normal").put("high")),
            "dedupe_key" to JSONObject().put("type", "string"),
            "updates_task_id" to JSONObject().put("type", JSONArray().put("integer").put("null")),
            "snooze" to snooze,
            "event" to event,
            "assistant_request" to JSONObject().put("type", "string"),
        )
        obj("items" to JSONObject().put("type", "array").put("items", item))
    }

    private fun obj(vararg fields: Pair<String, JSONObject>) = JSONObject()
        .put("type", "object")
        .put("properties", JSONObject().apply { fields.forEach { (name, spec) -> put(name, spec) } })
        .put("required", JSONArray(fields.map { it.first }))
        .put("additionalProperties", false)

    fun parse(answer: JSONObject, zone: ZoneId): List<TaskDraft> {
        val items = answer.optJSONArray("items") ?: return emptyList()
        return List(items.length()) { index ->
            runCatching {
                val item = items.getJSONObject(index)
                val snooze = item.optJSONObject("snooze") ?: JSONObject()
                val options = snooze.optJSONArray("options") ?: JSONArray()
                TaskDraft(
                    inboxId = item.getLong("inbox_id"),
                    isTask = item.optBoolean("is_task") && item.optString("title").isNotBlank(),
                    language = item.optString("language").take(20),
                    title = item.optString("title").trim().take(120),
                    notes = item.optString("notes").trim().take(400),
                    deadline = time(item, "deadline", zone),
                    remindAt = time(item, "remind_at", zone),
                    priority = item.optString("priority").takeIf { it in setOf("low", "normal", "high") } ?: "normal",
                    dedupeKey = item.optString("dedupe_key").trim().take(80),
                    updatesTaskId = if (item.isNull("updates_task_id")) null else item.optLong("updates_task_id"),
                    snoozeAllowed = snooze.optBoolean("allowed"),
                    snoozeOptions = List(options.length()) { i ->
                        val option = options.optJSONObject(i) ?: return@List null
                        val at = parseTime(option.optString("at"), zone) ?: return@List null
                        SnoozeOption(option.optString("label").trim().take(40), at)
                    }.filterNotNull().sortedBy { it.at }.take(MAX_SNOOZE_OPTIONS),
                    snoozeLatest = time(snooze, "latest", zone),
                    event = event(item.optJSONObject("event"), item.optString("title"), zone),
                    assistantRequest = item.optString("assistant_request").trim().take(1200),
                )
            }.getOrNull()
        }.filterNotNull()
    }

    private fun event(json: JSONObject?, fallbackTitle: String, zone: ZoneId): ProposedEvent? {
        if (json == null || !json.optBoolean("create")) return null
        val allDay = json.optBoolean("all_day")
        val start = time(json, "start", zone) ?: return null
        val end = time(json, "end", zone)?.takeIf { it > start }
        val title = json.optString("title").trim().ifEmpty { fallbackTitle.trim() }.take(120)
        if (title.isEmpty()) return null
        return ProposedEvent(title, start, end, allDay, json.optString("location").trim().take(200), json.optBoolean("time_certain"))
    }

    private fun time(json: JSONObject, field: String, zone: ZoneId): Long? =
        if (json.isNull(field)) null else parseTime(json.optString(field), zone)

    /** Accepts full ISO times, times without an offset (taken as local), or bare dates (end of day). */
    fun parseTime(value: String?, zone: ZoneId): Long? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }
            .recoverCatching { LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli() }
            .recoverCatching { LocalDate.parse(text).atTime(23, 59).atZone(zone).toInstant().toEpochMilli() }
            .getOrNull()
    }

    private fun iso(time: Long, zone: ZoneId): String =
        java.time.Instant.ofEpochMilli(time).atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /** Turns a snooze plan into the JSON stored with the task. */
    fun encodePlan(draft: TaskDraft): String = JSONObject()
        .put("allowed", draft.snoozeAllowed)
        .put("latest", draft.snoozeLatest ?: JSONObject.NULL)
        .put("options", JSONArray(draft.snoozeOptions.map { JSONObject().put("label", it.label).put("at", it.at) }))
        .toString()
}
