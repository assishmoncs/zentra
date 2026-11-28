package com.hsissa.zentra.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.CountDownTimer
import android.os.IBinder
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import com.hsissa.zentra.R
import com.hsissa.zentra.ui.MainActivity
import com.hsissa.zentra.util.NotificationHelper
import com.hsissa.zentra.widget.ZentraWidgetProvider
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FocusSessionService : Service() {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var countDownTimer: CountDownTimer? = null
    private lateinit var sessionStore: FocusSessionStore

    var isRunning = false
        private set
    var remainingTimeMillis: Long = 0
        private set
    var isBreak: Boolean = false
        private set

    var onTickListener: ((Long) -> Unit)? = null
    var onFinishListener: (() -> Unit)? = null

    inner class LocalBinder : Binder() {
        fun getService(): FocusSessionService = this@FocusSessionService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createNotificationChannel(this)
        sessionStore = FocusSessionStore(applicationContext)
        sessionStore.active()?.let { restoreSession(it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SESSION -> {
                val minutes = intent.getIntExtra(EXTRA_DURATION_MINUTES, DEFAULT_DURATION_MINUTES)
                startSession(minutes, intent.getBooleanExtra(EXTRA_IS_BREAK, false))
            }
            ACTION_STOP_SESSION -> {
                stopSession()
            }
            ACTION_RECOVER_OVERDUE -> {
                val active = sessionStore.active()
                if (active != null && active.end <= System.currentTimeMillis()) {
                    restoreSession(active)
                } else {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    fun startSession(durationMinutes: Int = DEFAULT_DURATION_MINUTES, isBreak: Boolean = false) {
        val existing = sessionStore.active()
        if (existing != null) {
            if (existing.end <= System.currentTimeMillis()) {
                // Complete the overdue session cleanly instead of blocking new sessions
                restoreSession(existing)
            }
            return
        }
        if (durationMinutes !in 1..1440) return
        restoreSession(sessionStore.start(durationMinutes, isBreak))
    }

    private fun restoreSession(session: FocusSessionStore.Session) {
        countDownTimer?.cancel()
        isBreak = session.isBreak
        val totalMs = (session.end - System.currentTimeMillis()).coerceAtLeast(0L)
        remainingTimeMillis = totalMs
        isRunning = true
        isSessionActive = true
        refreshTileAndWidget()

        // Use native Android chronometer countdown instead of per-second Binder notify() calls
        startForeground(
            NOTIFICATION_ID,
            buildOngoingNotification(
                title = if (isBreak) "Break in Progress" else "Focus Session in Progress",
                content = if (isBreak) "Take a break (${formatTime(totalMs)})" else "Stay focused (${formatTime(totalMs)})",
                targetEndTimeMillis = session.end
            )
        )

        countDownTimer = object : CountDownTimer(totalMs, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                remainingTimeMillis = millisUntilFinished
                onTickListener?.invoke(millisUntilFinished)
            }

            override fun onFinish() {
                remainingTimeMillis = 0
                serviceScope.launch {
                    try {
                        sessionStore.complete(session.id)
                    } catch (_: Exception) {
                        // The independently scheduled worker retries durable completion.
                    }
                    withContext(Dispatchers.Main) {
                        isRunning = false
                        isSessionActive = false
                        refreshTileAndWidget()
                        onFinishListener?.invoke()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        NotificationHelper.showFocusFinishedNotification(applicationContext, isBreak)
                        stopSelf()
                    }
                }
            }
        }.start()
    }

    fun stopSession() {
        countDownTimer?.cancel()
        sessionStore.cancel()
        isRunning = false
        isSessionActive = false
        remainingTimeMillis = 0
        refreshTileAndWidget()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        countDownTimer?.cancel()
        isSessionActive = false
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun refreshTileAndWidget() {
        TileService.requestListeningState(this, ComponentName(this, FocusTileService::class.java))
        ZentraWidgetProvider.notifyWidgetDataChanged(applicationContext)
    }

    private fun buildOngoingNotification(
        title: String,
        content: String,
        targetEndTimeMillis: Long
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FocusSessionService::class.java).apply {
            action = ACTION_STOP_SESSION
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NotificationHelper.CHANNEL_FOCUS_ONGOING)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_notif_zentra)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(targetEndTimeMillis)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .addAction(0, getString(R.string.focus_session_stop), stopPendingIntent)
            .build()
    }

    private fun formatTime(millis: Long): String {
        val minutes = (millis / 1000) / 60
        val seconds = (millis / 1000) % 60
        return String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
    }

    companion object {
        const val CHANNEL_ID = NotificationHelper.CHANNEL_FOCUS_ONGOING
        const val NOTIFICATION_ID = 2001
        const val NOTIFICATION_ID_ALERT = 2002
        const val ACTION_START_SESSION = "com.hsissa.zentra.action.START_FOCUS_SESSION"
        const val ACTION_STOP_SESSION = "com.hsissa.zentra.action.STOP_FOCUS_SESSION"
        const val ACTION_RECOVER_OVERDUE = "com.hsissa.zentra.action.RECOVER_OVERDUE_SESSION"
        const val EXTRA_DURATION_MINUTES = "extra_duration_minutes"
        const val EXTRA_IS_BREAK = "extra_is_break"
        const val DEFAULT_DURATION_MINUTES = 25

        @Volatile
        var isSessionActive: Boolean = false
            private set
    }
}
