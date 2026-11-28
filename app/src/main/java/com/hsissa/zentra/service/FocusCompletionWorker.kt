package com.hsissa.zentra.service

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.hsissa.zentra.util.NotificationHelper
import com.hsissa.zentra.widget.ZentraWidgetProvider

class FocusCompletionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong("session_id", 0L)
        val store = FocusSessionStore(applicationContext)
        val session = store.active() ?: return Result.success()
        if (session.id != id) return Result.success()
        if (System.currentTimeMillis() < session.end) return Result.retry()
        return try {
            val completed = store.complete(id)
            TileService.requestListeningState(
                applicationContext,
                ComponentName(applicationContext, FocusTileService::class.java)
            )
            ZentraWidgetProvider.notifyWidgetDataChanged(applicationContext)
            if (completed && !FocusSessionService.isSessionActive) {
                NotificationHelper.showFocusFinishedNotification(applicationContext, session.isBreak)
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
