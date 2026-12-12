// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/**
 * The AI assistant a task's request is handed to. Stillbell never sends anything itself: it
 * opens the assistant with the request filled in, and the user reads it and presses Send. The
 * assistant's own connectors (Gmail, GitHub…) do the work. Saved by [name], so don't rename.
 */
enum class Assistant(val label: String, val packageName: String, private val webUrl: String) {
    CLAUDE("Claude", "com.anthropic.claude", "https://claude.ai/new?q="),
    CHATGPT("ChatGPT", "com.openai.chatgpt", "https://chatgpt.com/?q=");

    /** The app's share screen when it's installed; otherwise the website with the request in the URL. */
    fun intent(context: Context, request: String): Intent {
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, request).setPackage(packageName)
        val target = if (share.resolveActivity(context.packageManager) != null) share
        else Intent(Intent.ACTION_VIEW, Uri.parse(webUrl + Uri.encode(request)))
        return target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    companion object {
        fun from(name: String?): Assistant = entries.firstOrNull { it.name == name } ?: CLAUDE

        /**
         * Opens the chosen assistant with [taskId]'s request, from an activity or a notification
         * button. Goes through [HandoffActivity], which also copies the request.
         */
        fun handoffIntent(context: Context, taskId: Long): Intent =
            Intent(context, HandoffActivity::class.java)
                .setData(Uri.Builder().scheme("stillbell").authority("handoff").appendPath(taskId.toString()).build())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}

/**
 * An invisible screen between a task and the assistant. Notification buttons must open an
 * activity directly (Android blocks starting one from a broadcast), and this one copies the
 * request first, so it can be pasted if the assistant opens without it.
 */
class HandoffActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.data?.pathSegments?.firstOrNull()?.toLongOrNull()
        val task = id?.let { TaskStore.get(this).byId(it) }
        val request = task?.assistantRequest.orEmpty()
        if (request.isNotEmpty()) {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Request", request))
            val assistant = TasksModule.assistant(this)
            runCatching { startActivity(assistant.intent(this, request)) }
                .onFailure { Toast.makeText(this, "Couldn't open ${assistant.label}. The request is copied.", Toast.LENGTH_LONG).show() }
        }
        finish()
    }
}
