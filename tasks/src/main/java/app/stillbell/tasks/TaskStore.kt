// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** A notification waiting to be turned into a task (or dropped) by the agent. */
data class InboxEntry(
    val id: Long,
    val key: String,
    val app: String,
    val title: String,
    val body: String,
    val conversation: String,
    val time: Long,
)

enum class TaskStatus { OPEN, SNOOZED, DONE, DISMISSED, PASSED }

data class Task(
    val id: Long,
    val title: String,
    val notes: String,
    val language: String,
    val deadline: Long?,
    val remindAt: Long?,
    val priority: String,
    val status: TaskStatus,
    val snoozedUntil: Long?,
    val snoozeCount: Int,
    val sourceApp: String,
    val snoozePlan: String,
    val closedAt: Long?,
    /** What to ask the user's AI assistant about this task; empty when there's nothing to ask. */
    val assistantRequest: String = "",
    /** The calendar event the model found, whether or not it's been added. */
    val eventProposal: ProposedEvent? = null,
    /** The calendar event this task is linked to, once added (or found already there). */
    val eventId: Long? = null,
    /** True when Stillbell created [eventId], so it may move it; false for the user's own event. */
    val eventOwned: Boolean = false,
)

/**
 * Tasks keep their own database so the app's notification history never needs a migration.
 * The full schema is created now; the agent loop (milestone 2) and the task lifecycle
 * (milestone 3) fill it.
 */
class TaskStore private constructor(context: Context) : SQLiteOpenHelper(context, "tasks.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE task_inbox (
            id INTEGER PRIMARY KEY, key TEXT, app TEXT, title TEXT, body TEXT, conversation TEXT,
            time INTEGER, state TEXT NOT NULL DEFAULT 'pending', attempts INTEGER NOT NULL DEFAULT 0
        )""")
        db.execSQL("CREATE INDEX inbox_state ON task_inbox(state)")
        db.execSQL("""CREATE TABLE tasks (
            id INTEGER PRIMARY KEY, title TEXT NOT NULL, notes TEXT, language TEXT,
            deadline INTEGER, remind_at INTEGER, priority TEXT NOT NULL DEFAULT 'normal',
            status TEXT NOT NULL DEFAULT 'OPEN', snoozed_until INTEGER, snooze_plan TEXT,
            snooze_count INTEGER NOT NULL DEFAULT 0, dedupe_key TEXT, source_app TEXT, source_key TEXT,
            created INTEGER, updated INTEGER, closed_at INTEGER
        )""")
        addActionColumns(db)
        db.execSQL("CREATE INDEX tasks_status ON tasks(status)")
        db.execSQL("CREATE INDEX tasks_dedupe ON tasks(dedupe_key)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addActionColumns(db)
    }

    /** Version 2: the assistant request and the calendar event. */
    private fun addActionColumns(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE tasks ADD COLUMN assistant_request TEXT")
        db.execSQL("ALTER TABLE tasks ADD COLUMN event_proposal TEXT")
        db.execSQL("ALTER TABLE tasks ADD COLUMN event_id INTEGER")
        db.execSQL("ALTER TABLE tasks ADD COLUMN event_owned INTEGER NOT NULL DEFAULT 0")
    }

    fun enqueue(entry: InboxEntry): Long = writableDatabase.insertOrThrow("task_inbox", null, ContentValues().apply {
        put("key", entry.key)
        put("app", entry.app)
        put("title", entry.title.take(300))
        put("body", entry.body.take(MAX_BODY))
        put("conversation", entry.conversation)
        put("time", entry.time)
    })

    fun pendingCount(): Int = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM task_inbox WHERE state = 'pending'", null,
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun pending(limit: Int = 20): List<InboxEntry> = readableDatabase.rawQuery(
        "SELECT id, key, app, title, body, conversation, time FROM task_inbox WHERE state = 'pending' ORDER BY id LIMIT ?",
        arrayOf(limit.toString()),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(InboxEntry(
                cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getString(4), cursor.getString(5), cursor.getLong(6),
            ))
        }
    }

    private val columns = "id, title, notes, language, deadline, remind_at, priority, status, snoozed_until, " +
        "snooze_count, source_app, snooze_plan, closed_at, assistant_request, event_proposal, event_id, event_owned"

    private fun select(where: String, args: Array<String>? = null, order: String = "id"): List<Task> =
        readableDatabase.rawQuery("SELECT $columns FROM tasks WHERE $where ORDER BY $order", args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Task(
                    id = cursor.getLong(0),
                    title = cursor.getString(1),
                    notes = cursor.getString(2).orEmpty(),
                    language = cursor.getString(3).orEmpty(),
                    deadline = if (cursor.isNull(4)) null else cursor.getLong(4),
                    remindAt = if (cursor.isNull(5)) null else cursor.getLong(5),
                    priority = cursor.getString(6),
                    status = runCatching { TaskStatus.valueOf(cursor.getString(7)) }.getOrDefault(TaskStatus.OPEN),
                    snoozedUntil = if (cursor.isNull(8)) null else cursor.getLong(8),
                    snoozeCount = cursor.getInt(9),
                    sourceApp = cursor.getString(10).orEmpty(),
                    snoozePlan = cursor.getString(11).orEmpty(),
                    closedAt = if (cursor.isNull(12)) null else cursor.getLong(12),
                    assistantRequest = cursor.getString(13).orEmpty(),
                    eventProposal = ProposedEvent.decode(cursor.getString(14)),
                    eventId = if (cursor.isNull(15)) null else cursor.getLong(15),
                    eventOwned = cursor.getInt(16) != 0,
                ))
            }
        }

    /**
     * What the Tasks tab lists, in the order to do them: soonest deadline first, then priority,
     * undated last. Done tasks stay visible for a week so they can be reopened.
     */
    fun listed(): List<Task> = select(
        "status IN ('OPEN', 'SNOOZED', 'PASSED', 'DONE')",
        order = "deadline IS NULL, deadline, CASE priority WHEN 'high' THEN 0 WHEN 'normal' THEN 1 ELSE 2 END, id",
    )

    /** Tasks that may still need an alarm. */
    fun scheduled(): List<Task> = select("status IN ('OPEN', 'SNOOZED')")

    fun byId(id: Long): Task? = select("id = ?", arrayOf(id.toString())).firstOrNull()

    fun setStatus(id: Long, status: TaskStatus, now: Long, snoozedUntil: Long? = null, countSnooze: Boolean = false) {
        writableDatabase.execSQL(
            "UPDATE tasks SET status = ?, snoozed_until = ?, updated = ?, closed_at = ?" +
                (if (countSnooze) ", snooze_count = snooze_count + 1" else "") + " WHERE id = ?",
            arrayOf<Any?>(
                status.name, snoozedUntil, now,
                if (status == TaskStatus.OPEN || status == TaskStatus.SNOOZED) null else now, id,
            ),
        )
    }

    /** The reminder has been shown; a reboot shouldn't show it again. */
    fun clearReminder(id: Long) {
        writableDatabase.execSQL("UPDATE tasks SET remind_at = NULL WHERE id = ?", arrayOf<Any>(id))
    }

    /** Ids of open or snoozed tasks whose deadline has gone by; the caller marks them passed. */
    fun overdue(now: Long): List<Long> = select(
        "status IN ('OPEN', 'SNOOZED') AND deadline IS NOT NULL AND deadline <= ?", arrayOf(now.toString()),
    ).map { it.id }

    /** Forgets done and passed tasks after a week, and dismissed ones after 30 days. */
    fun cleanUp(now: Long) {
        writableDatabase.delete(
            "tasks", "(status IN ('DONE', 'PASSED') AND COALESCE(closed_at, updated) < ?) OR (status = 'DISMISSED' AND closed_at < ?)",
            arrayOf((now - KEEP_CLOSED).toString(), (now - DISMISS_MEMORY).toString()),
        )
    }

    fun markInbox(ids: Collection<Long>, state: String) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL(
            "UPDATE task_inbox SET state = ? WHERE id IN (${ids.joinToString(",")})", arrayOf(state),
        )
        purgeInbox()
    }

    /**
     * Counts a failed attempt; after [MAX_ATTEMPTS] the notification is given up on.
     * Returns the ids that were just given up on.
     */
    fun failInbox(ids: Collection<Long>): List<Long> {
        if (ids.isEmpty()) return emptyList()
        val list = ids.joinToString(",")
        writableDatabase.execSQL("UPDATE task_inbox SET attempts = attempts + 1 WHERE id IN ($list)")
        val failed = readableDatabase.rawQuery(
            "SELECT id FROM task_inbox WHERE id IN ($list) AND state = 'pending' AND attempts >= $MAX_ATTEMPTS", null,
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        writableDatabase.execSQL("UPDATE task_inbox SET state = 'failed' WHERE attempts >= $MAX_ATTEMPTS AND state = 'pending'")
        return failed
    }

    private fun purgeInbox() {
        val dayAgo = System.currentTimeMillis() - 86_400_000L
        writableDatabase.delete("task_inbox", "state != 'pending' AND time < ?", arrayOf(dayAgo.toString()))
    }

    internal fun openForPrompt(): List<PromptTask> = readableDatabase.rawQuery(
        "SELECT id, title, dedupe_key, deadline FROM tasks WHERE status IN ('OPEN', 'SNOOZED') ORDER BY updated DESC LIMIT 30",
        null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(PromptTask(
                cursor.getLong(0), cursor.getString(1), cursor.getString(2).orEmpty(),
                if (cursor.isNull(3)) null else cursor.getLong(3),
            ))
        }
    }

    /** Dedupe keys of tasks dismissed in the last 30 days, so the agent won't create them again. */
    fun dismissedKeys(now: Long): List<String> = readableDatabase.rawQuery(
        "SELECT DISTINCT dedupe_key FROM tasks WHERE status = 'DISMISSED' AND dedupe_key != '' AND closed_at > ? LIMIT 50",
        arrayOf((now - DISMISS_MEMORY).toString()),
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    data class Merge(val outcome: String, val taskId: Long?)

    /** Inserts a new task or updates the matching open one. Outcome is "created", "updated" or "skipped". */
    fun merge(draft: TaskDraft, sourceApp: String, sourceKey: String, now: Long): Merge {
        val db = writableDatabase
        if (draft.dedupeKey.isNotEmpty() && draft.dedupeKey in dismissedKeys(now)) return Merge("skipped", null)
        val existing = draft.updatesTaskId?.takeIf { openTaskExists(it) }
            ?: draft.dedupeKey.takeIf { it.isNotEmpty() }?.let { key ->
                db.rawQuery(
                    "SELECT id FROM tasks WHERE dedupe_key = ? AND status IN ('OPEN', 'SNOOZED') LIMIT 1", arrayOf(key),
                ).use { if (it.moveToFirst()) it.getLong(0) else null }
            }
        val values = ContentValues().apply {
            put("title", draft.title)
            put("notes", draft.notes)
            put("language", draft.language)
            if (draft.deadline != null) put("deadline", draft.deadline) else putNull("deadline")
            if (draft.remindAt != null) put("remind_at", draft.remindAt) else putNull("remind_at")
            put("priority", draft.priority)
            put("snooze_plan", TaskPrompt.encodePlan(draft))
            put("dedupe_key", draft.dedupeKey)
            put("updated", now)
            // An update without these keeps what the task had.
            if (draft.assistantRequest.isNotEmpty()) put("assistant_request", draft.assistantRequest)
            draft.event?.let { put("event_proposal", it.encode()) }
        }
        return if (existing != null) {
            db.update("tasks", values, "id = ?", arrayOf(existing.toString()))
            Merge("updated", existing)
        } else {
            values.put("status", TaskStatus.OPEN.name)
            values.put("source_app", sourceApp)
            values.put("source_key", sourceKey)
            values.put("created", now)
            Merge("created", db.insertOrThrow("tasks", null, values))
        }
    }

    /** Links [id] to a calendar event, or unlinks it when [eventId] is null. */
    fun setEvent(id: Long, eventId: Long?, owned: Boolean) {
        writableDatabase.execSQL(
            "UPDATE tasks SET event_id = ?, event_owned = ? WHERE id = ?", arrayOf<Any?>(eventId, if (owned) 1 else 0, id),
        )
    }

    private fun openTaskExists(id: Long): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM tasks WHERE id = ? AND status IN ('OPEN', 'SNOOZED')", arrayOf(id.toString()),
    ).use { it.moveToFirst() }

    /** Drops notifications that were never sent, e.g. when Tasks is turned off. Tasks themselves stay. */
    fun clearInbox() {
        writableDatabase.delete("task_inbox", null, null)
    }

    companion object {
        /** Longest notification body kept, and later sent to the provider. */
        const val MAX_BODY = 1000
        private const val MAX_ATTEMPTS = 3
        private const val DISMISS_MEMORY = 30L * 86_400_000L
        private const val KEEP_CLOSED = 7L * 86_400_000L

        @Volatile private var instance: TaskStore? = null

        fun get(context: Context): TaskStore = instance ?: synchronized(this) {
            instance ?: TaskStore(context.applicationContext).also { instance = it }
        }
    }
}
