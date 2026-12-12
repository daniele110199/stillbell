// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import android.content.Context
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/** What the Tasks tab shows about the current setup. The API key itself is never exposed. */
data class TasksSetup(val provider: Provider, val model: String)

/** How the last agent run went. */
data class TasksStatus(val lastRun: Long, val error: String?, val keyRejected: Boolean, val created: Int)

/**
 * The only entry point the app uses. Tasks is off until the user picks a provider and pastes
 * a key in the Tasks tab; while it's off, nothing is queued and nothing is sent anywhere.
 */
object TasksModule {
    private const val PREFS = "stillbell_tasks"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_MODEL = "model"
    private const val KEY_SECRET = "api_key"
    private const val KEY_ACTIVE = "active"
    private const val KEY_LAST_RUN = "last_run"
    private const val KEY_ERROR = "last_error"
    private const val KEY_REJECTED = "key_rejected"
    private const val KEY_CREATED = "last_created"
    private const val KEY_CALENDAR = "calendar_on"
    private const val KEY_ASSISTANT = "assistant"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isActive(context: Context): Boolean = prefs(context).run {
        getBoolean(KEY_ACTIVE, false) && Provider.from(getString(KEY_PROVIDER, null)) != null &&
            !getString(KEY_SECRET, null).isNullOrEmpty()
    }

    fun setup(context: Context): TasksSetup? {
        if (!isActive(context)) return null
        val prefs = prefs(context)
        val provider = Provider.from(prefs.getString(KEY_PROVIDER, null)) ?: return null
        return TasksSetup(provider, prefs.getString(KEY_MODEL, null).orEmpty())
    }

    /** Checks the form before saving; returns a message for the user, or null when it's fine. */
    fun validate(provider: Provider?, model: String, apiKey: String): String? = when {
        provider == null -> "Choose a provider"
        apiKey.isBlank() -> "Paste your ${provider.label} API key"
        apiKey.trim().any { it.isWhitespace() } -> "The API key shouldn't contain spaces"
        model.isBlank() -> "Enter a model name"
        !provider.supported -> "${provider.label} support is coming soon"
        else -> null
    }

    /** Encrypts and saves the key, then turns Tasks on. Returns false if the form is invalid. */
    fun activate(context: Context, provider: Provider, model: String, apiKey: String): Boolean {
        if (validate(provider, model, apiKey) != null) return false
        val sealed = KeyVault.encrypt(apiKey.trim())
        return prefs(context).edit()
            .putString(KEY_PROVIDER, provider.name)
            .putString(KEY_MODEL, model.trim())
            .putString(KEY_SECRET, sealed)
            .putBoolean(KEY_ACTIVE, true)
            .remove(KEY_ERROR)
            .remove(KEY_REJECTED)
            .commit()
            .also { if (it && pendingCount(context) > 0) TaskAgent.schedule(context, now = true) }
    }

    /** Turns Tasks off: deletes the key and unsent notifications. Existing tasks and choices stay. */
    fun deactivate(context: Context) {
        TaskAgent.cancel(context)
        val prefs = prefs(context)
        val calendar = prefs.getBoolean(KEY_CALENDAR, false)
        val assistant = prefs.getString(KEY_ASSISTANT, null)
        prefs.edit().clear().putBoolean(KEY_CALENDAR, calendar).putString(KEY_ASSISTANT, assistant).commit()
        KeyVault.delete()
        TaskStore.get(context).clearInbox()
    }

    /** Whether appointments the model is sure about go straight into the calendar. */
    fun calendarOn(context: Context): Boolean = prefs(context).getBoolean(KEY_CALENDAR, false)

    fun setCalendarOn(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_CALENDAR, on).apply()
    }

    /** Where "Ask" buttons send a task's request. */
    fun assistant(context: Context): Assistant = Assistant.from(prefs(context).getString(KEY_ASSISTANT, null))

    fun setAssistant(context: Context, assistant: Assistant) {
        prefs(context).edit().putString(KEY_ASSISTANT, assistant.name).apply()
    }

    /** For the provider adapters in milestone 2. Never log or display the result. */
    internal fun apiKey(context: Context): String? =
        prefs(context).getString(KEY_SECRET, null)?.let(KeyVault::decrypt)

    /**
     * Queues a notification for the agent. Called from the notification listener when a
     * "Make task" rule matches. Returns false when Tasks is off, so the caller can leave
     * the notification alone.
     */
    fun enqueue(
        context: Context, key: String, app: String, title: String, body: String, conversation: String, time: Long,
    ): Boolean {
        if (!isActive(context)) return false
        TaskStore.get(context).enqueue(InboxEntry(0, key, app, title, body, conversation, time))
        TaskAgent.schedule(context)
        return true
    }

    /**
     * Set by the app to update its notification history when the agent decides what a queued
     * notification became. Called on a background thread with the notification's app and time.
     */
    @Volatile var historyHook: ((app: String, time: Long, outcome: String) -> Unit)? = null

    internal fun report(entry: InboxEntry, outcome: String) {
        runCatching { historyHook?.invoke(entry.app, entry.time, outcome) }
    }

    fun pendingCount(context: Context): Int = TaskStore.get(context).pendingCount()

    /** The Tasks tab's list. Marks passed tasks first, so the list is never stale. */
    fun tasks(context: Context): List<Task> {
        TaskActions.sweep(context)
        return TaskStore.get(context).listed()
    }

    fun status(context: Context): TasksStatus = prefs(context).run {
        TasksStatus(
            getLong(KEY_LAST_RUN, 0),
            getString(KEY_ERROR, null),
            getBoolean(KEY_REJECTED, false),
            getInt(KEY_CREATED, 0),
        )
    }

    internal fun noteResult(context: Context, error: String?, rejected: Boolean, created: Int = 0) {
        prefs(context).edit()
            .putLong(KEY_LAST_RUN, System.currentTimeMillis())
            .putString(KEY_ERROR, error)
            .putBoolean(KEY_REJECTED, rejected)
            .putInt(KEY_CREATED, created)
            .apply()
    }

    /** Sends the queue now instead of waiting for the batch window (still needs a network). */
    fun sendNow(context: Context) {
        if (isActive(context)) TaskAgent.schedule(context, now = true)
    }

    /**
     * Tries a key and model with a made-up notification, before anything is saved.
     * Blocking: call it off the main thread. Throws [ProviderException] with a readable message.
     */
    fun test(provider: Provider, model: String, apiKey: String): TaskDraft? {
        val client = provider.client() ?: throw ProviderException(-1, "${provider.label} support is coming soon")
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val sample = PromptNotification(
            1, "Calendar", "Dentist appointment",
            "Reminder: check-up with Dr. Keller on Tuesday at 15:00. Please arrive 10 minutes early.",
            "", now.toInstant().toEpochMilli(),
        )
        val answer = client.complete(
            model.trim(), apiKey.trim(), TaskPrompt.system(zone, Locale.getDefault()),
            TaskPrompt.user(now, listOf(sample), emptyList(), emptyList()), TaskPrompt.schema,
        )
        return TaskPrompt.parse(answer, zone).firstOrNull { it.isTask }
    }

    /** Lists the models the key can use. Blocking: call it off the main thread. */
    fun models(provider: Provider, apiKey: String): List<String> =
        provider.client()?.models(apiKey.trim()) ?: throw ProviderException(-1, "${provider.label} support is coming soon")
}
