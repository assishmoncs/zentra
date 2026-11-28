package com.hsissa.zentra.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.hsissa.zentra.R
import com.hsissa.zentra.service.FocusSessionService
import com.hsissa.zentra.service.ZentraActionReceiver
import com.hsissa.zentra.ui.MainActivity
import com.hsissa.zentra.ui.MindfulnessOverlayActivity

/**
 * Centralized notification channel registration and alert dispatcher.
 * Uses a dedicated monochrome 24dp vector icon ([R.drawable.ic_notif_zentra])
 * and separates ongoing status channels from actionable heads-up alert channels.
 */
object NotificationHelper {
    private const val TAG = "NotificationHelper"

    const val CHANNEL_MINDFULNESS = "mindfulness_alerts"
    const val CHANNEL_FOCUS_ONGOING = "focus_session_channel"
    const val CHANNEL_FOCUS_ALERTS = "focus_session_alerts"
    const val CHANNEL_BG_MONITOR = "background_monitor_channel"

    const val NOTIF_ID_CONTINUOUS_BREAK = 3001
    const val NOTIF_ID_DAILY_BUDGET = 3002
    const val NOTIF_ID_FOCUS_SHIELD = 3003
    const val NOTIF_ID_BG_MONITOR = 3010

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val channels = listOf(
            NotificationChannel(
                CHANNEL_MINDFULNESS,
                "Mindfulness & Usage Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "App limit alerts, daily budget updates, and continuous usage break reminders."
            },
            NotificationChannel(
                CHANNEL_FOCUS_ONGOING,
                "Active Focus Timer",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Silent ongoing countdown while a focus or break session is running."
                setShowBadge(false)
            },
            NotificationChannel(
                CHANNEL_FOCUS_ALERTS,
                "Focus Session Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority alerts when a focus session finishes or Focus Shield triggers."
            },
            NotificationChannel(
                CHANNEL_BG_MONITOR,
                "Live Screen-Time Monitor",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Unobtrusive live screen time and score status when background monitoring is enabled."
                setShowBadge(false)
            }
        )

        manager.createNotificationChannels(channels)
    }

    fun canPostNotifications(context: Context, channelId: String = CHANNEL_MINDFULNESS): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
        }
        val compat = NotificationManagerCompat.from(context)
        if (!compat.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = manager.getNotificationChannel(channelId)
            if (ch != null && ch.importance == NotificationManager.IMPORTANCE_NONE) return false
        }
        return true
    }

    fun showMindfulnessNotification(
        context: Context,
        title: String,
        message: String,
        exceededAppName: String? = null,
        packageName: String? = null
    ): Boolean {
        createNotificationChannel(context)
        if (!canPostNotifications(context, CHANNEL_MINDFULNESS)) return false

        val notifId = (packageName ?: exceededAppName)?.hashCode() ?: 1001
        val overlayIntent = Intent(context, MindfulnessOverlayActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (!exceededAppName.isNullOrBlank()) {
                putExtra(MindfulnessOverlayActivity.EXTRA_APP_NAME, exceededAppName)
            }
            if (!packageName.isNullOrBlank()) {
                putExtra(MindfulnessOverlayActivity.EXTRA_PACKAGE_NAME, packageName)
            }
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            overlayIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_MINDFULNESS)
            .setSmallIcon(R.drawable.ic_notif_zentra)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(contentPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .addAction(0, context.getString(R.string.action_mindful_pause), contentPendingIntent)

        if (!packageName.isNullOrBlank()) {
            val snoozeIntent = Intent(context, ZentraActionReceiver::class.java).apply {
                action = ZentraActionReceiver.ACTION_SNOOZE_APP
                putExtra(ZentraActionReceiver.EXTRA_PACKAGE_NAME, packageName)
                putExtra(ZentraActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
            }
            val snoozePendingIntent = PendingIntent.getBroadcast(
                context,
                notifId + 17,
                snoozeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, context.getString(R.string.action_snooze_15m), snoozePendingIntent)
        }

        return safeNotify(context, notifId, builder.build())
    }

    fun showContinuousBreakNotification(
        context: Context,
        continuousMinutes: Int
    ): Boolean {
        createNotificationChannel(context)
        if (!canPostNotifications(context, CHANNEL_MINDFULNESS)) return false

        val title = context.getString(R.string.break_reminder_title)
        val message = context.getString(R.string.break_reminder_message, continuousMinutes)

        val overlayIntent = Intent(context, MindfulnessOverlayActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MindfulnessOverlayActivity.EXTRA_APP_NAME, context.getString(R.string.break_reminder_subject))
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            NOTIF_ID_CONTINUOUS_BREAK,
            overlayIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val startBreakIntent = Intent(context, ZentraActionReceiver::class.java).apply {
            action = ZentraActionReceiver.ACTION_START_BREAK
            putExtra(ZentraActionReceiver.EXTRA_NOTIFICATION_ID, NOTIF_ID_CONTINUOUS_BREAK)
        }
        val startBreakPending = PendingIntent.getBroadcast(
            context,
            NOTIF_ID_CONTINUOUS_BREAK + 1,
            startBreakIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_MINDFULNESS)
            .setSmallIcon(R.drawable.ic_notif_zentra)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .addAction(0, context.getString(R.string.break_start), startBreakPending)
            .addAction(0, context.getString(R.string.action_mindful_pause), contentIntent)

        return safeNotify(context, NOTIF_ID_CONTINUOUS_BREAK, builder.build())
    }

    fun showDailyBudgetNotification(
        context: Context,
        usedFormatted: String,
        budgetFormatted: String,
        isExceeded: Boolean
    ): Boolean {
        createNotificationChannel(context)
        if (!canPostNotifications(context, CHANNEL_MINDFULNESS)) return false

        val title = context.getString(
            if (isExceeded) R.string.budget_exceeded_title else R.string.budget_warning_title
        )
        val message = context.getString(
            if (isExceeded) R.string.budget_exceeded_message else R.string.budget_warning_message,
            usedFormatted,
            budgetFormatted
        )

        val mainIntent = PendingIntent.getActivity(
            context,
            NOTIF_ID_DAILY_BUDGET,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_MINDFULNESS)
            .setSmallIcon(R.drawable.ic_notif_zentra)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(mainIntent)
            .setAutoCancel(true)

        return safeNotify(context, NOTIF_ID_DAILY_BUDGET, builder.build())
    }

    fun showFocusShieldNotification(
        context: Context,
        appName: String,
        packageName: String
    ): Boolean {
        createNotificationChannel(context)
        if (!canPostNotifications(context, CHANNEL_FOCUS_ALERTS)) return false

        val title = context.getString(R.string.focus_shield_alert_title)
        val message = context.getString(R.string.focus_shield_alert_message, appName)

        val overlayIntent = Intent(context, MindfulnessOverlayActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MindfulnessOverlayActivity.EXTRA_APP_NAME, appName)
            putExtra(MindfulnessOverlayActivity.EXTRA_PACKAGE_NAME, packageName)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            NOTIF_ID_FOCUS_SHIELD,
            overlayIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_FOCUS_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_zentra)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        return safeNotify(context, NOTIF_ID_FOCUS_SHIELD, builder.build())
    }

    fun showFocusFinishedNotification(
        context: Context,
        isBreak: Boolean
    ): Boolean {
        createNotificationChannel(context)
        if (!canPostNotifications(context, CHANNEL_FOCUS_ALERTS)) return false

        val mainIntent = PendingIntent.getActivity(
            context,
            FocusSessionService.NOTIFICATION_ID + 10,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_FOCUS_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_zentra)
            .setContentTitle(if (isBreak) "Break Finished!" else "Focus Session Finished!")
            .setContentText(if (isBreak) "Your break is complete. Ready to focus again?" else "Great job staying focused.")
            .setContentIntent(mainIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        if (!isBreak) {
            val breakIntent = Intent(context, ZentraActionReceiver::class.java).apply {
                action = ZentraActionReceiver.ACTION_START_BREAK
                putExtra(ZentraActionReceiver.EXTRA_NOTIFICATION_ID, FocusSessionService.NOTIFICATION_ID_ALERT)
            }
            val breakPending = PendingIntent.getBroadcast(
                context,
                FocusSessionService.NOTIFICATION_ID_ALERT + 1,
                breakIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, context.getString(R.string.break_start), breakPending)
        }

        return safeNotify(context, FocusSessionService.NOTIFICATION_ID_ALERT, builder.build())
    }

    private fun safeNotify(
        context: Context,
        notificationId: Int,
        notification: android.app.Notification
    ): Boolean {
        return try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission revoked before notify()", e)
            false
        }
    }
}
