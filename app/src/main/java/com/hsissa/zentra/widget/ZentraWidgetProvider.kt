package com.hsissa.zentra.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.hsissa.zentra.R
import com.hsissa.zentra.core.ScoreManager
import com.hsissa.zentra.core.SettingsManager
import com.hsissa.zentra.service.FocusSessionService
import com.hsissa.zentra.service.FocusSessionStore
import com.hsissa.zentra.service.TodayUsageResult
import com.hsissa.zentra.service.UsageStatsHelper
import com.hsissa.zentra.ui.MainActivity
import com.hsissa.zentra.util.TimeFormatter
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Interactive Zentra Home Screen Widget.
 * Displays Focus Score, today's Screen Time, Unlocks count, active Focus countdown status,
 * a live Refresh button (async UsageStats refresh via goAsync), and a 1-tap Focus toggle.
 */
class ZentraWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_WIDGET_REFRESH -> {
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val result = UsageStatsHelper.getTodaySummaryResult(context, forceRefresh = true)
                        val settings = SettingsManager.getInstance(context)
                        if (result is TodayUsageResult.Success) {
                            val score = ScoreManager.computeScore(result.summary.weightedScreenTimeMillis)
                            settings.setLastWidgetTelemetry(
                                score = score,
                                screenTimeMillis = result.summary.totalScreenTimeMillis,
                                unlockCount = result.summary.unlockCount
                            )
                        }
                        notifyWidgetDataChanged(context)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            ACTION_WIDGET_TOGGLE_FOCUS -> {
                val store = FocusSessionStore(context.applicationContext)
                val active = store.active()
                val now = System.currentTimeMillis()
                if (active != null && active.end > now) {
                    val stopIntent = Intent(context, FocusSessionService::class.java).apply {
                        action = FocusSessionService.ACTION_STOP_SESSION
                    }
                    context.startService(stopIntent)
                } else {
                    val startIntent = Intent(context, FocusSessionService::class.java).apply {
                        action = FocusSessionService.ACTION_START_SESSION
                        putExtra(FocusSessionService.EXTRA_DURATION_MINUTES, FocusSessionService.DEFAULT_DURATION_MINUTES)
                    }
                    ContextCompat.startForegroundService(context, startIntent)
                }
                notifyWidgetDataChanged(context)
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (UsageStatsHelper.hasUsagePermission(context)) {
                    val result = UsageStatsHelper.getTodaySummaryResult(context)
                    if (result is TodayUsageResult.Success) {
                        val score = ScoreManager.computeScore(result.summary.weightedScreenTimeMillis)
                        SettingsManager.getInstance(context).setLastWidgetTelemetry(
                            score = score,
                            screenTimeMillis = result.summary.totalScreenTimeMillis,
                            unlockCount = result.summary.unlockCount
                        )
                    }
                }
                for (appWidgetId in appWidgetIds) {
                    updateAppWidget(context, appWidgetManager, appWidgetId)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_WIDGET_REFRESH = "com.hsissa.zentra.widget.ACTION_REFRESH"
        const val ACTION_WIDGET_TOGGLE_FOCUS = "com.hsissa.zentra.widget.ACTION_TOGGLE_FOCUS"

        fun updateAppWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val openPending = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val refreshPending = PendingIntent.getBroadcast(
                context,
                1,
                Intent(context, ZentraWidgetProvider::class.java).apply { action = ACTION_WIDGET_REFRESH },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val focusTogglePending = PendingIntent.getBroadcast(
                context,
                2,
                Intent(context, ZentraWidgetProvider::class.java).apply { action = ACTION_WIDGET_TOGGLE_FOCUS },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val settings = SettingsManager.getInstance(context)
            val lastScore = settings.getLastFocusScore()
            val screenTimeMillis = settings.getLastScreenTimeMillis()
            val unlockCount = settings.getLastUnlockCount()

            val scoreText = lastScore?.let { "$it" } ?: context.getString(R.string.score_placeholder)
            val screenTimeText = if (screenTimeMillis >= 0L) {
                context.getString(R.string.widget_screen_time_format, TimeFormatter.formatMillis(screenTimeMillis))
            } else {
                context.getString(R.string.widget_screen_time_placeholder)
            }
            val unlocksText = if (unlockCount >= 0) {
                context.getString(R.string.widget_unlocks_format, unlockCount)
            } else {
                context.getString(R.string.widget_unlocks_placeholder)
            }

            val scoreColor = when {
                lastScore == null -> ContextCompat.getColor(context, R.color.text_primary)
                ScoreManager.isHighScore(lastScore) -> ContextCompat.getColor(context, R.color.score_high)
                ScoreManager.isMidScore(lastScore) -> ContextCompat.getColor(context, R.color.score_mid)
                else -> ContextCompat.getColor(context, R.color.score_low)
            }

            val activeSession = FocusSessionStore(context.applicationContext).active()
            val now = System.currentTimeMillis()
            val focusBtnText = if (activeSession != null && activeSession.end > now) {
                val minsLeft = ceil((activeSession.end - now) / 60_000.0).toInt().coerceAtLeast(1)
                context.getString(R.string.widget_focus_stop_format, minsLeft)
            } else {
                context.getString(R.string.widget_focus_start)
            }

            val views = RemoteViews(context.packageName, R.layout.widget_zentra).apply {
                setOnClickPendingIntent(R.id.widget_container, openPending)
                setOnClickPendingIntent(R.id.btnWidgetRefresh, refreshPending)
                setOnClickPendingIntent(R.id.btnWidgetFocus, focusTogglePending)
                setTextViewText(R.id.tvWidgetScore, scoreText)
                setTextColor(R.id.tvWidgetScore, scoreColor)
                setTextViewText(R.id.tvWidgetScreenTime, screenTimeText)
                setTextViewText(R.id.tvWidgetUnlocks, unlocksText)
                setTextViewText(R.id.btnWidgetFocus, focusBtnText)
            }

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }

        fun notifyWidgetDataChanged(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val componentName = ComponentName(context, ZentraWidgetProvider::class.java)
            val widgetIds = appWidgetManager.getAppWidgetIds(componentName)
            for (id in widgetIds) {
                updateAppWidget(context, appWidgetManager, id)
            }
        }
    }
}
