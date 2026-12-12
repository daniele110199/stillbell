// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.app.Application
import app.stillbell.tasks.TasksModule

/** Connects the Tasks module to the notification history, in every process start. */
class StillbellApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TasksModule.historyHook = { app, time, outcome ->
            NotificationLog.get(this).updateOutcome(app, time, QUEUED_FOR_TASK, outcome)
        }
    }

    companion object {
        const val QUEUED_FOR_TASK = "Queued for task"
    }
}
