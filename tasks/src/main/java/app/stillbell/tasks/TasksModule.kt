// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import android.content.Context

/** What the Tasks tab shows about the current setup. The API key itself is never exposed. */
data class TasksSetup(val provider: Provider, val model: String)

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
            .commit()
    }

    /** Turns Tasks off: deletes the key and unsent notifications. Existing tasks stay. */
    fun deactivate(context: Context) {
        prefs(context).edit().clear().commit()
        KeyVault.delete()
        TaskStore.get(context).clearInbox()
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
        return true
    }

    fun pendingCount(context: Context): Int = TaskStore.get(context).pendingCount()

    fun tasks(context: Context): List<Task> = TaskStore.get(context).active()
}
