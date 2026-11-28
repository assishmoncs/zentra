package com.hsissa.zentra.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hsissa.zentra.R
import com.hsissa.zentra.core.AppLimitManager
import com.hsissa.zentra.core.ScoreManager
import com.hsissa.zentra.core.SettingsManager
import com.hsissa.zentra.data.local.AppDatabase
import com.hsissa.zentra.ui.MainActivity
import com.hsissa.zentra.ui.MindfulnessOverlayActivity
import com.hsissa.zentra.util.NotificationHelper
import com.hsissa.zentra.util.TimeFormatter
import com.hsissa.zentra.widget.ZentraWidgetProvider
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Battery-smart real-time Digital Wellbeing background monitor.
 *
 * Key design choices:
 * - Opt-in foreground service (`specialUse`) with an unobtrusive `IMPORTANCE_MIN` status notification.
 * - Listens to [Intent.ACTION_SCREEN_ON], [Intent.ACTION_SCREEN_OFF], and [Intent.ACTION_USER_PRESENT].
 *   When the screen turns off, polling pauses completely (0% background CPU drain).
 * - Tracks continuous uninterrupted screen-on time and notifies the user after their configured
 *   threshold (resets after a >= 2-minute screen-off break).
 * - Monitors foreground apps every 30s while the screen is active for:
 *   1. Focus Mode Distraction Shield (distracting app opened during an active focus session)
 *   2. Per-app daily limits (80% heads-up warning + 100% limit alert + optional Mindful Pause)
 *   3. Daily total screen-time budget (80% warning + 100% limit alert)
 * - Periodically refreshes the home screen widget and live status notification.
 */
class UsageMonitorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    @Volatile
    private var screenActiveSinceMillis: Long = 0L

    @Volatile
    private var screenOffSinceMillis: Long = 0L

    @Volatile
    private var lastBreakNotifiedMillis: Long = 0L

    @Volatile
    private var lastFocusShieldPackage: String? = null

    @Volatile
    private var lastFocusShieldNotifiedMillis: Long = 0L

    @Volatile
    private var lastWidgetSyncMillis: Long = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = System.currentTimeMillis()
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffSinceMillis = now
                    stopPollingLoop()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    // Reset continuous timer only if the user actually took a >= 2 min break
                    if (screenActiveSinceMillis == 0L ||
                        (screenOffSinceMillis > 0L && (now - screenOffSinceMillis) >= BREAK_RESET_MS)
                    ) {
                        screenActiveSinceMillis = now
                        lastBreakNotifiedMillis = 0L
                    }
                    screenOffSinceMillis = 0L
                    startPollingLoop()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createNotificationChannel(this)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_MONITOR) {
            stopSelf()
            return START_NOT_STICKY
        }

        val settings = SettingsManager.getInstance(applicationContext)
        if (!settings.isBackgroundMonitorEnabled() || !UsageStatsHelper.hasUsagePermission(applicationContext)) {
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        startForeground(
            NotificationHelper.NOTIF_ID_BG_MONITOR,
            buildStatusNotification(getString(R.string.bg_monitor_starting))
        )

        if (UsageStatsHelper.isScreenInteractiveAndUnlocked(applicationContext)) {
            if (screenActiveSinceMillis == 0L) {
                screenActiveSinceMillis = System.currentTimeMillis()
            }
            startPollingLoop()
        }

        return START_STICKY
    }

    private fun startPollingLoop() {
        if (monitorJob?.isActive == true) return
        monitorJob = serviceScope.launch {
            while (isActive) {
                try {
                    if (UsageStatsHelper.isScreenInteractiveAndUnlocked(applicationContext)) {
                        runMonitoringCycle()
                    } else {
                        break
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Monitoring cycle failed", e)
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopPollingLoop() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private suspend fun runMonitoringCycle() {
        val context = applicationContext
        val settings = SettingsManager.getInstance(context)
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        val quietHours = settings.isWithinQuietHours()

        // 1. Continuous screen-on break reminder ("notify after particular time")
        if (settings.isContinuousBreakEnabled() && !quietHours && screenActiveSinceMillis > 0L) {
            val thresholdMinutes = settings.getContinuousBreakMinutes()
            val continuousMillis = now - screenActiveSinceMillis
            val thresholdMillis = thresholdMinutes * 60_000L
            val cooldownElapsed = (now - lastBreakNotifiedMillis) >= thresholdMillis
            if (continuousMillis >= thresholdMillis && cooldownElapsed) {
                val mins = (continuousMillis / 60_000L).toInt().coerceAtLeast(thresholdMinutes)
                if (NotificationHelper.showContinuousBreakNotification(context, mins)) {
                    lastBreakNotifiedMillis = now
                }
            }
        }

        // 2. Fast foreground check for Focus Mode Distraction Shield
        val foregroundPkg = UsageStatsHelper.getCurrentForegroundPackage(context)
        if (foregroundPkg != null && foregroundPkg != context.packageName) {
            if (FocusSessionService.isSessionActive && settings.isFocusShieldEnabled()) {
                val category = UsageStatsHelper.getCategory(context, foregroundPkg)
                val cooldownPassed = foregroundPkg != lastFocusShieldPackage ||
                    (now - lastFocusShieldNotifiedMillis) >= FOCUS_SHIELD_COOLDOWN_MS
                if (category == AppCategory.DISTRACTING && !settings.isAppSnoozed(foregroundPkg, now) && cooldownPassed) {
                    val appName = UsageStatsHelper.resolveAppName(context, foregroundPkg)
                    if (NotificationHelper.showFocusShieldNotification(context, appName, foregroundPkg)) {
                        lastFocusShieldPackage = foregroundPkg
                        lastFocusShieldNotifiedMillis = now
                    }
                }
            }
        }

        // 3. Today's summary check (cached for 15s inside UsageStatsHelper)
        val todayResult = UsageStatsHelper.getTodaySummaryResult(context)
        if (todayResult !is TodayUsageResult.Success) return
        val summary = todayResult.summary
        val score = ScoreManager.computeScore(summary.weightedScreenTimeMillis)

        // Update persistent low-priority status notification
        val statusText = getString(
            R.string.bg_monitor_status_format,
            TimeFormatter.formatMillis(summary.totalScreenTimeMillis),
            score,
            summary.unlockCount
        )
        updateStatusNotification(statusText)

        // Sync widget & cached telemetry every 5 minutes
        settings.setLastWidgetTelemetry(score, summary.totalScreenTimeMillis, summary.unlockCount)
        if ((now - lastWidgetSyncMillis) >= WIDGET_SYNC_INTERVAL_MS) {
            ZentraWidgetProvider.notifyWidgetDataChanged(context)
            lastWidgetSyncMillis = now
        }

        if (quietHours) return

        // 4. Daily total screen-time budget check (80% warning & 100% exceeded)
        if (settings.isDailyBudgetEnabled()) {
            val budgetMinutes = settings.getDailyScreenBudgetMinutes()
            val budgetMillis = budgetMinutes * 60_000L
            val usedMillis = summary.totalScreenTimeMillis
            val usedFormatted = TimeFormatter.formatMillis(usedMillis)
            val budgetFormatted = TimeFormatter.formatMillis(budgetMillis)
            if (usedMillis >= budgetMillis && !settings.wasBudgetExceededToday(today)) {
                if (NotificationHelper.showDailyBudgetNotification(context, usedFormatted, budgetFormatted, isExceeded = true)) {
                    settings.markBudgetExceededToday(today)
                }
            } else if (usedMillis >= (budgetMillis * 0.8).toLong() && !settings.wasBudgetWarnedToday(today)) {
                if (NotificationHelper.showDailyBudgetNotification(context, usedFormatted, budgetFormatted, isExceeded = false)) {
                    settings.markBudgetWarnedToday(today)
                }
            }
        }

        // 5. Per-app limits (80% warning + 100% alert + optional Mindful Pause on active app)
        val limitManager = AppLimitManager(AppDatabase.getDatabase(context).usageDao())
        val limits = limitManager.getAllLimits().associateBy { it.packageName }

        for (app in summary.fullUsageList) {
            if (settings.isAppSnoozed(app.packageName, now)) continue
            val limit = limits[app.packageName]
            if (limit != null && limit.isEnabled) {
                val limitMillis = limit.limitMinutes * 60_000L
                if (app.totalTimeMillis >= limitMillis) {
                    if (!settings.wasRemindedToday(app.packageName, today)) {
                        val sent = NotificationHelper.showMindfulnessNotification(
                            context = context,
                            title = getString(R.string.limit_reached_title, app.appName),
                            message = getString(R.string.limit_reached_message, app.formattedTime, limit.limitMinutes),
                            exceededAppName = app.appName,
                            packageName = app.packageName
                        )
                        if (sent) settings.markRemindedToday(app.packageName, today)
                        if (settings.isStrictInterventionEnabled() && foregroundPkg == app.packageName) {
                            launchMindfulPauseOverlay(app.appName, app.packageName)
                        }
                    }
                } else if (app.totalTimeMillis >= (limitMillis * 0.8).toLong() && !settings.wasWarnedToday(app.packageName, today)) {
                    val remainingMins = ((limitMillis - app.totalTimeMillis) / 60_000L).coerceAtLeast(1L)
                    val sent = NotificationHelper.showMindfulnessNotification(
                        context = context,
                        title = getString(R.string.limit_warning_title, app.appName),
                        message = getString(R.string.limit_warning_message, remainingMins),
                        exceededAppName = app.appName,
                        packageName = app.packageName
                    )
                    if (sent) settings.markWarnedToday(app.packageName, today)
                }
            } else if (settings.areDefaultRemindersEnabled() &&
                app.category == AppCategory.DISTRACTING &&
                app.totalTimeMinutes >= settings.getDefaultReminderMinutes() &&
                !settings.wasRemindedToday(app.packageName, today)
            ) {
                val sent = NotificationHelper.showMindfulnessNotification(
                    context = context,
                    title = "Mindfulness Check-in",
                    message = "You've spent ${app.formattedTime} on ${app.appName} today. Tap for a short mindful pause.",
                    exceededAppName = app.appName,
                    packageName = app.packageName
                )
                if (sent) settings.markRemindedToday(app.packageName, today)
            }
        }
    }

    private fun launchMindfulPauseOverlay(appName: String, packageName: String) {
        try {
            val intent = Intent(this, MindfulnessOverlayActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MindfulnessOverlayActivity.EXTRA_APP_NAME, appName)
                putExtra(MindfulnessOverlayActivity.EXTRA_PACKAGE_NAME, packageName)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to launch Mindful Pause overlay from background", e)
        }
    }

    private fun buildStatusNotification(statusText: String): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPending = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, ZentraActionReceiver::class.java).apply {
                action = ZentraActionReceiver.ACTION_STOP_MONITOR
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NotificationHelper.CHANNEL_BG_MONITOR)
            .setSmallIcon(R.drawable.ic_notif_zentra)
            .setContentTitle(getString(R.string.bg_monitor_title))
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .addAction(0, getString(R.string.bg_monitor_pause_action), stopPending)
            .build()
    }

    private fun updateStatusNotification(statusText: String) {
        if (!NotificationHelper.canPostNotifications(this, NotificationHelper.CHANNEL_BG_MONITOR)) return
        try {
            NotificationManagerCompat.from(this)
                .notify(NotificationHelper.NOTIF_ID_BG_MONITOR, buildStatusNotification(statusText))
        } catch (_: SecurityException) {
        }
    }

    override fun onDestroy() {
        isRunning = false
        stopPollingLoop()
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "UsageMonitorService"
        private const val POLL_INTERVAL_MS = 30_000L
        private const val BREAK_RESET_MS = 2 * 60_000L
        private const val FOCUS_SHIELD_COOLDOWN_MS = 5 * 60_000L
        private const val WIDGET_SYNC_INTERVAL_MS = 5 * 60_000L

        const val ACTION_START_MONITOR = "com.hsissa.zentra.action.START_USAGE_MONITOR"
        const val ACTION_STOP_MONITOR = "com.hsissa.zentra.action.STOP_USAGE_MONITOR"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, UsageMonitorService::class.java).apply {
                action = ACTION_START_MONITOR
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, UsageMonitorService::class.java).apply {
                action = ACTION_STOP_MONITOR
            }
            context.startService(intent)
        }
    }
}
