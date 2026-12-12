// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class LogEntry(val app: String, val title: String, val body: String, val time: Long, val outcome: String)

class NotificationLog private constructor(context: Context) :
    SQLiteOpenHelper(context, "notifications.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE history (
            id INTEGER PRIMARY KEY, app TEXT, title TEXT, body TEXT, time INTEGER, outcome TEXT
        )""")
        db.execSQL("CREATE TABLE pending (key TEXT PRIMARY KEY, until_ms INTEGER)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun record(entry: LogEntry) {
        writableDatabase.run {
            beginTransaction()
            try {
                insertOrThrow("history", null, ContentValues().apply {
                    put("app", entry.app)
                    put("title", entry.title.take(300))
                    put("body", entry.body.take(2000))
                    put("time", entry.time)
                    put("outcome", entry.outcome)
                })
                execSQL("DELETE FROM history WHERE id IN (SELECT id FROM history ORDER BY id DESC LIMIT -1 OFFSET 500)")
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
        }
    }

    fun entries(): List<LogEntry> = readableDatabase.rawQuery(
        "SELECT app, title, body, time, outcome FROM history ORDER BY id DESC", null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(LogEntry(
                cursor.getString(0), cursor.getString(1), cursor.getString(2),
                cursor.getLong(3), cursor.getString(4),
            ))
        }
    }

    /** Replaces a placeholder outcome once the real one is known, e.g. what the Tasks agent decided. */
    fun updateOutcome(app: String, time: Long, from: String, to: String) {
        writableDatabase.update("history", ContentValues().apply { put("outcome", to) },
            "app = ? AND time = ? AND outcome = ?", arrayOf(app, time.toString(), from))
    }

    fun clear() { writableDatabase.delete("history", null, null) }

    fun trackSnooze(key: String, until: Long) {
        writableDatabase.delete("pending", "until_ms < ?", arrayOf((System.currentTimeMillis() - 86_400_000).toString()))
        writableDatabase.insertWithOnConflict("pending", null, ContentValues().apply {
            put("key", key)
            put("until_ms", until)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun snoozedUntil(key: String): Long? = readableDatabase.rawQuery(
        "SELECT until_ms FROM pending WHERE key = ?", arrayOf(key),
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun forgetSnooze(key: String) { writableDatabase.delete("pending", "key = ?", arrayOf(key)) }

    companion object {
        @Volatile private var instance: NotificationLog? = null

        fun get(context: Context): NotificationLog = instance ?: synchronized(this) {
            instance ?: NotificationLog(context.applicationContext).also { instance = it }
        }
    }
}
