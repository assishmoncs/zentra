package com.hsissa.zentra.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hsissa.zentra.core.SettingsManager

/**
 * Handles quick-action taps directly from Zentra notifications without opening an Activity.
 */
class ZentraActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        when (intent.action) {
            ACTION_SNOOZE_APP -> {
                val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME)
                if (!pkg.isNullOrBlank()) {
                    SettingsManager.getInstance(context).snoozeAppUntil(
                        pkg,
                        System.currentTimeMillis() + SNOOZE_DURATION_MILLIS
                    )
                }
                if (notifId != -1) {
                    NotificationManagerCompat.from(context).cancel(notifId)
                }
            }
            ACTION_START_BREAK -> {
                val breakIntent = Intent(context, FocusSessionService::class.java).apply {
                    action = FocusSessionService.ACTION_START_SESSION
                    putExtra(FocusSessionService.EXTRA_DURATION_MINUTES, 5)
                    putExtra(FocusSessionService.EXTRA_IS_BREAK, true)
                }
                ContextCompat.startForegroundService(context, breakIntent)
                if (notifId != -1) {
                    NotificationManagerCompat.from(context).cancel(notifId)
                }
            }
            ACTION_STOP_MONITOR -> {
                SettingsManager.getInstance(context).setBackgroundMonitorEnabled(false)
                val stopIntent = Intent(context, UsageMonitorService::class.java).apply {
                    action = UsageMonitorService.ACTION_STOP_MONITOR
                }
                context.startService(stopIntent)
            }
        }
    }

    companion object {
        const val ACTION_SNOOZE_APP = "com.hsissa.zentra.action.SNOOZE_APP"
        const val ACTION_START_BREAK = "com.hsissa.zentra.action.START_BREAK"
        const val ACTION_STOP_MONITOR = "com.hsissa.zentra.action.STOP_MONITOR"

        const val EXTRA_PACKAGE_NAME = "extra_package_name"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"

        private const val SNOOZE_DURATION_MILLIS = 15 * 60_000L
    }
}
