// SPDX-License-Identifier: GPL-3.0-or-later
package app.stillbell.tasks

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/** Sends queued notifications to the provider in batches and merges the answers into tasks. */
internal object TaskAgent {
    private const val JOB_ID = 0x5741 // "WA": Stillbell agent
    private const val BATCH_DELAY_MS = 2 * 60_000L
    private const val BATCH_SIZE = 20
    private const val MAX_BATCHES = 5

    enum class Outcome { DONE, RETRY, STOPPED }

    /**
     * Schedules a run. The first notification of a burst starts a 2-minute window, so a chat
     * burst goes out as one request; [now] skips the wait (the "Send now" button).
     */
    fun schedule(context: Context, now: Boolean = false) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (!now && scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, TaskSyncJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setMinimumLatency(if (now) 0 else BATCH_DELAY_MS)
            .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build()
        scheduler.schedule(job)
    }

    fun cancel(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }

    fun process(context: Context): Outcome {
        val setup = TasksModule.setup(context) ?: return Outcome.STOPPED
        if (TasksModule.status(context).keyRejected) return Outcome.STOPPED
        val client = setup.provider.client() ?: return Outcome.STOPPED
        val apiKey = TasksModule.apiKey(context)
        if (apiKey == null) {
            TasksModule.noteResult(context, "Couldn't read the saved key. Turn Tasks off and on again.", rejected = true)
            return Outcome.STOPPED
        }
        val store = TaskStore.get(context)
        val zone = ZoneId.systemDefault()
        val locale = Locale.getDefault()
        repeat(MAX_BATCHES) {
            val batch = store.pending(BATCH_SIZE)
            if (batch.isEmpty()) return Outcome.DONE
            val now = ZonedDateTime.now(zone)
            val user = TaskPrompt.user(
                now,
                batch.map { PromptNotification(it.id, appLabel(context, it.app), it.title, it.body, it.conversation, it.time) },
                store.openForPrompt(),
                store.dismissedKeys(System.currentTimeMillis()),
            )
            val drafts = try {
                TaskPrompt.parse(client.complete(setup.model, apiKey, TaskPrompt.system(zone, locale), user, TaskPrompt.schema), zone)
            } catch (e: ProviderException) {
                TasksModule.noteResult(context, e.message, rejected = e.unauthorized)
                return when {
                    e.unauthorized -> Outcome.STOPPED
                    e.retryable -> Outcome.RETRY
                    else -> {
                        reportFailed(store, batch, store.failInbox(batch.map { it.id }))
                        if (store.pendingCount() > 0) Outcome.RETRY else Outcome.DONE
                    }
                }
            } catch (e: Exception) {
                TasksModule.noteResult(context, "Unexpected answer: ${e.javaClass.simpleName}", rejected = false)
                reportFailed(store, batch, store.failInbox(batch.map { it.id }))
                return if (store.pendingCount() > 0) Outcome.RETRY else Outcome.DONE
            }
            val byId = drafts.associateBy { it.inboxId }
            val handled = ArrayList<Long>()
            val unanswered = ArrayList<Long>()
            var created = 0
            batch.forEach { entry ->
                val draft = byId[entry.id]
                when {
                    draft == null -> unanswered += entry.id
                    draft.isTask -> {
                        val merge = store.merge(draft, entry.app, entry.key, System.currentTimeMillis())
                        merge.taskId?.let { id ->
                            if (draft.event != null) TaskActions.autoAddEvent(context, id, appLabel(context, entry.app))
                            store.byId(id)?.let { TaskActions.schedule(context, it) }
                        }
                        if (merge.outcome == "created") created++
                        TasksModule.report(entry, when (merge.outcome) {
                            "created" -> "Task created"
                            "updated" -> "Task updated"
                            else -> "Dismissed before"
                        })
                        handled += entry.id
                    }
                    else -> {
                        TasksModule.report(entry, "Not a task")
                        handled += entry.id
                    }
                }
            }
            store.markInbox(handled, "done")
            reportFailed(store, batch, store.failInbox(unanswered))
            TasksModule.noteResult(context, null, rejected = false, created = created)
        }
        return if (store.pendingCount() > 0) Outcome.RETRY else Outcome.DONE
    }

    private fun reportFailed(store: TaskStore, batch: List<InboxEntry>, failed: List<Long>) {
        batch.filter { it.id in failed }.forEach { TasksModule.report(it, "Task failed") }
    }

    private fun appLabel(context: Context, pkg: String): String = runCatching {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)
}

/** Runs [TaskAgent.process] off the main thread when the scheduler says the network is there. */
class TaskSyncJob : JobService() {
    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker = Thread {
            val outcome = runCatching { TaskAgent.process(applicationContext) }.getOrDefault(TaskAgent.Outcome.RETRY)
            jobFinished(params, outcome == TaskAgent.Outcome.RETRY)
        }.apply { start() }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return true
    }
}
