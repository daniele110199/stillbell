// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Adds the events the model finds to the phone's calendar through Android's calendar provider.
 * Events go to the primary calendar of a synced account (normally Google), so they show up
 * everywhere. Needs the calendar permission, which the user grants from the Tasks tab.
 */
object TaskCalendar {
    private const val HOUR = 60 * 60_000L
    private const val DAY = 24 * HOUR
    private const val DUPLICATE_WINDOW = 30 * 60_000L

    val PERMISSIONS = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    fun permitted(context: Context): Boolean =
        PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** The calendar setting is on and Android still grants the permission. */
    fun enabled(context: Context): Boolean = TasksModule.calendarOn(context) && permitted(context)

    /**
     * Puts [event] in the calendar. If an event with a similar title already starts around the
     * same time, links to it instead of adding a duplicate. Returns the event id and whether
     * Stillbell created it, or null when there's no writable calendar.
     */
    fun add(context: Context, event: ProposedEvent, notes: String): Pair<Long, Boolean>? {
        if (!permitted(context)) return null
        findExisting(context, event)?.let { return it to false }
        val calendar = writableCalendar(context) ?: return null
        val uri = runCatching {
            context.contentResolver.insert(Events.CONTENT_URI, values(event, notes).apply { put(Events.CALENDAR_ID, calendar) })
        }.getOrNull() ?: return null
        return ContentUris.parseId(uri) to true
    }

    /** Moves an event Stillbell created to the model's new details. */
    fun update(context: Context, eventId: Long, event: ProposedEvent, notes: String): Boolean = permitted(context) &&
        runCatching {
            context.contentResolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), values(event, notes), null, null) > 0
        }.getOrDefault(false)

    fun remove(context: Context, eventId: Long): Boolean = permitted(context) && runCatching {
        context.contentResolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), null, null) > 0
    }.getOrDefault(false)

    fun exists(context: Context, eventId: Long): Boolean = permitted(context) && runCatching {
        context.contentResolver.query(
            ContentUris.withAppendedId(Events.CONTENT_URI, eventId), arrayOf(Events._ID), "${Events.DELETED} = 0", null, null,
        )?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    /** Opens an event in the calendar app. */
    fun viewIntent(eventId: Long): Intent =
        Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(Events.CONTENT_URI, eventId)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** The calendar app's "new event" screen, filled in. Works without the permission. */
    fun insertIntent(event: ProposedEvent, notes: String): Intent = Intent(Intent.ACTION_INSERT, Events.CONTENT_URI).apply {
        val (start, end) = span(event)
        putExtra(Events.TITLE, event.title)
        putExtra(Events.DESCRIPTION, notes)
        if (event.location.isNotEmpty()) putExtra(Events.EVENT_LOCATION, event.location)
        putExtra(Events.ALL_DAY, event.allDay)
        putExtra("beginTime", start)
        putExtra("endTime", end)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun values(event: ProposedEvent, notes: String) = ContentValues().apply {
        val (start, end) = span(event)
        put(Events.TITLE, event.title)
        put(Events.DESCRIPTION, notes)
        put(Events.EVENT_LOCATION, event.location)
        put(Events.DTSTART, start)
        put(Events.DTEND, end)
        put(Events.ALL_DAY, if (event.allDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, if (event.allDay) "UTC" else ZoneId.systemDefault().id)
    }

    /** Start and end in the form the provider wants: all-day events run UTC midnight to midnight. */
    private fun span(event: ProposedEvent): Pair<Long, Long> {
        if (!event.allDay) return event.start to (event.end ?: (event.start + HOUR))
        val zone = ZoneId.systemDefault()
        val first = Instant.ofEpochMilli(event.start).atZone(zone).toLocalDate()
        val last = event.end?.let { Instant.ofEpochMilli(it - 1).atZone(zone).toLocalDate() }?.takeIf { !it.isBefore(first) } ?: first
        val start = first.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        return start to last.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    /** The primary calendar of a synced account the user can write to; Google accounts first. */
    private fun writableCalendar(context: Context): Long? = runCatching {
        context.contentResolver.query(
            Calendars.CONTENT_URI,
            arrayOf(Calendars._ID, Calendars.IS_PRIMARY, Calendars.ACCOUNT_TYPE, Calendars.ACCOUNT_NAME, Calendars.OWNER_ACCOUNT),
            "${Calendars.VISIBLE} = 1 AND ${Calendars.SYNC_EVENTS} = 1 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ${Calendars.CAL_ACCESS_CONTRIBUTOR}",
            null, null,
        )?.use { cursor ->
            var best: Long? = null
            var bestScore = -1
            while (cursor.moveToNext()) {
                val score = (if (cursor.getInt(1) == 1) 4 else 0) +
                    (if (cursor.getString(2) == "com.google") 2 else 0) +
                    (if (cursor.getString(3) != null && cursor.getString(3) == cursor.getString(4)) 1 else 0)
                if (score > bestScore) {
                    best = cursor.getLong(0)
                    bestScore = score
                }
            }
            best
        }
    }.getOrNull()

    /** An event already in the calendar that starts near [event] and shares a word of its title. */
    private fun findExisting(context: Context, event: ProposedEvent): Long? = runCatching {
        val (start, _) = span(event)
        val window = if (event.allDay) DAY else DUPLICATE_WINDOW
        val uri = Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, start - window)
            ContentUris.appendId(it, start + window)
        }.build()
        val words = words(event.title)
        context.contentResolver.query(uri, arrayOf(Instances.EVENT_ID, Instances.TITLE), null, null, null)?.use { cursor ->
            var found: Long? = null
            while (found == null && cursor.moveToNext()) {
                val other = cursor.getString(1).orEmpty()
                val same = if (words.isEmpty()) other.trim().equals(event.title.trim(), ignoreCase = true)
                else words.any { it in words(other) }
                if (same) found = cursor.getLong(0)
            }
            found
        }
    }.getOrNull()

    private fun words(title: String): Set<String> =
        title.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 4 }.toSet()
}
