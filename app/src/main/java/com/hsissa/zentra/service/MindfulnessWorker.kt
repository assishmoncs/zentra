package com.hsissa.zentra.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.hsissa.zentra.R
import com.hsissa.zentra.core.AppLimitManager
import com.hsissa.zentra.core.ScoreManager
import com.hsissa.zentra.core.SettingsManager
import com.hsissa.zentra.data.local.AppDatabase
import com.hsissa.zentra.util.NotificationHelper
import com.hsissa.zentra.util.TimeFormatter
import com.hsissa.zentra.widget.ZentraWidgetProvider
import java.time.LocalDate

class MindfulnessWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val settingsManager = SettingsManager.getInstance(applicationContext)
        val result = UsageStatsHelper.getTodaySummaryResult(applicationContext, forceRefresh = true)

        if (result is TodayUsageResult.Success) {
            val summary = result.summary
            val score = ScoreManager.computeScore(summary.weightedScreenTimeMillis)
            settingsManager.setLastWidgetTelemetry(
                score = score,
                screenTimeMillis = summary.totalScreenTimeMillis,
                unlockCount = summary.unlockCount
            )
            ZentraWidgetProvider.notifyWidgetDataChanged(applicationContext)

            // Respect configured Quiet Hours before dispatching mindfulness interventions
            if (settingsManager.isWithinQuietHours()) {
                return Result.success()
            }

            val now = System.currentTimeMillis()
            val today = LocalDate.now().toString()

            // Check continuous screen-on session break reminder (fallback when live monitor is off)
            if (!UsageMonitorService.isRunning && settingsManager.isContinuousBreakEnabled()) {
                val thresholdMinutes = settingsManager.getContinuousBreakMinutes()
                val continuousMinutes = (summary.continuousSessionMillis / 60_000L).toInt()
                if (continuousMinutes >= thresholdMinutes) {
                    NotificationHelper.showContinuousBreakNotification(applicationContext, continuousMinutes)
                }
            }

            // Check daily total screen-time budget
            if (settingsManager.isDailyBudgetEnabled()) {
                val budgetMillis = settingsManager.getDailyScreenBudgetMinutes() * 60_000L
                val usedFormatted = TimeFormatter.formatMillis(summary.totalScreenTimeMillis)
                val budgetFormatted = TimeFormatter.formatMillis(budgetMillis)
                if (summary.totalScreenTimeMillis >= budgetMillis && !settingsManager.wasBudgetExceededToday(today)) {
                    if (NotificationHelper.showDailyBudgetNotification(applicationContext, usedFormatted, budgetFormatted, isExceeded = true)) {
                        settingsManager.markBudgetExceededToday(today)
                    }
                } else if (summary.totalScreenTimeMillis >= (budgetMillis * 0.8).toLong() && !settingsManager.wasBudgetWarnedToday(today)) {
                    if (NotificationHelper.showDailyBudgetNotification(applicationContext, usedFormatted, budgetFormatted, isExceeded = false)) {
                        settingsManager.markBudgetWarnedToday(today)
                    }
                }
            }

            val limitManager = AppLimitManager(AppDatabase.getDatabase(applicationContext).usageDao())
            val limits = limitManager.getAllLimits().associateBy { it.packageName }

            for (app in summary.fullUsageList) {
                if (settingsManager.isAppSnoozed(app.packageName, now)) continue
                val limit = limits[app.packageName]
                if (limit != null && limit.isEnabled) {
                    val limitMillis = limit.limitMinutes * 60_000L
                    if (app.totalTimeMillis >= limitMillis && !settingsManager.wasRemindedToday(app.packageName, today)) {
                        val sent = NotificationHelper.showMindfulnessNotification(
                            context = applicationContext,
                            title = applicationContext.getString(R.string.limit_reached_title, app.appName),
                            message = applicationContext.getString(R.string.limit_reached_message, app.formattedTime, limit.limitMinutes),
                            exceededAppName = app.appName,
                            packageName = app.packageName
                        )
                        if (sent) settingsManager.markRemindedToday(app.packageName, today)
                    } else if (app.totalTimeMillis >= (limitMillis * 0.8).toLong() && !settingsManager.wasWarnedToday(app.packageName, today)) {
                        val remainingMins = ((limitMillis - app.totalTimeMillis) / 60_000L).coerceAtLeast(1L)
                        val sent = NotificationHelper.showMindfulnessNotification(
                            context = applicationContext,
                            title = applicationContext.getString(R.string.limit_warning_title, app.appName),
                            message = applicationContext.getString(R.string.limit_warning_message, remainingMins),
                            exceededAppName = app.appName,
                            packageName = app.packageName
                        )
                        if (sent) settingsManager.markWarnedToday(app.packageName, today)
                    }
                } else if (settingsManager.areDefaultRemindersEnabled() &&
                    app.category == AppCategory.DISTRACTING &&
                    app.totalTimeMinutes >= settingsManager.getDefaultReminderMinutes() &&
                    !settingsManager.wasRemindedToday(app.packageName, today)
                ) {
                    val sent = NotificationHelper.showMindfulnessNotification(
                        context = applicationContext,
                        title = "Mindfulness Check-in",
                        message = "You've spent ${app.formattedTime} on ${app.appName} today. Tap for a short mindful pause.",
                        exceededAppName = app.appName,
                        packageName = app.packageName
                    )
                    if (sent) settingsManager.markRemindedToday(app.packageName, today)
                }
            }
        } else if (result is TodayUsageResult.Error || (result is TodayUsageResult.Empty && result.isUnexpected)) {
            settingsManager.clearLastFocusScore()
            ZentraWidgetProvider.notifyWidgetDataChanged(applicationContext)
        }

        return Result.success()
    }
}
