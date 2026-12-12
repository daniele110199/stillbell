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
)

/**
 * Tasks keep their own database so the app's notification history never needs a migration.
 * The full schema is created now; the agent loop (milestone 2) and the task lifecycle
 * (milestone 3) fill it.
 */
class TaskStore private constructor(context: Context) : SQLiteOpenHelper(context, "tasks.db", null, 1) {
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
        db.execSQL("CREATE INDEX tasks_status ON tasks(status)")
        db.execSQL("CREATE INDEX tasks_dedupe ON tasks(dedupe_key)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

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

    /** Active tasks in the order to do them: soonest deadline first, then priority, undated last. */
    fun active(): List<Task> = readableDatabase.rawQuery(
        """SELECT id, title, notes, language, deadline, remind_at, priority, status, snoozed_until, snooze_count, source_app
           FROM tasks WHERE status IN ('OPEN', 'SNOOZED', 'PASSED')
           ORDER BY status = 'PASSED', deadline IS NULL, deadline,
                    CASE priority WHEN 'high' THEN 0 WHEN 'normal' THEN 1 ELSE 2 END, id""",
        null,
    ).use { cursor ->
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
            ))
        }
    }

    fun markInbox(ids: Collection<Long>, state: String) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL(
            "UPDATE task_inbox SET state = ? WHERE id IN (${ids.joinToString(",")})", arrayOf(state),
        )
        purgeInbox()
    }

    /** Counts a failed attempt; after [MAX_ATTEMPTS] the notification is given up on. */
    fun failInbox(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE task_inbox SET attempts = attempts + 1 WHERE id IN (${ids.joinToString(",")})")
        writableDatabase.execSQL("UPDATE task_inbox SET state = 'failed' WHERE attempts >= $MAX_ATTEMPTS AND state = 'pending'")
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

    /** Inserts a new task or updates the matching open one. Returns "created", "updated" or "skipped". */
    fun merge(draft: TaskDraft, sourceApp: String, sourceKey: String, now: Long): String {
        val db = writableDatabase
        if (draft.dedupeKey.isNotEmpty() && draft.dedupeKey in dismissedKeys(now)) return "skipped"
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
        }
        return if (existing != null) {
            db.update("tasks", values, "id = ?", arrayOf(existing.toString()))
            "updated"
        } else {
            values.put("status", TaskStatus.OPEN.name)
            values.put("source_app", sourceApp)
            values.put("source_key", sourceKey)
            values.put("created", now)
            db.insertOrThrow("tasks", null, values)
            "created"
        }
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

        @Volatile private var instance: TaskStore? = null

        fun get(context: Context): TaskStore = instance ?: synchronized(this) {
            instance ?: TaskStore(context.applicationContext).also { instance = it }
        }
    }
}
