package com.hsissa.zentra.core

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.hsissa.zentra.service.AppCategory
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.GeneralSecurityException
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages user preferences including custom app categories, goals, quiet hours,
 * background monitoring, continuous break reminders, daily screen-time budget,
 * Focus Shield, snoozes, and cached widget telemetry.
 */
@Singleton
class SettingsManager @Inject constructor(
    @ApplicationContext context: Context
) {
    private val appContext: Context = context.applicationContext
    private val categoryCache = ConcurrentHashMap<String, AppCategory>()

    private val prefs: SharedPreferences by lazy {
        createEncryptedPrefsWithRecovery(appContext)
    }

    init {
        synchronized(LOCK) {
            if (INSTANCE == null) {
                INSTANCE = this
            }
        }
    }

    private fun createEncryptedPrefsWithRecovery(context: Context): SharedPreferences {
        return try {
            createEncryptedPrefs(context)
        } catch (e: GeneralSecurityException) {
            Log.e(TAG, "Secure preferences unavailable; preserving encrypted settings", e)
            fallbackPrefs(context)
        } catch (e: Exception) {
            Log.e(TAG, "Secure preferences unavailable; preserving encrypted settings", e)
            fallbackPrefs(context)
        }
    }

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    @Volatile var usingFallbackPreferences: Boolean = false
        private set

    private fun fallbackPrefs(context: Context): SharedPreferences {
        // Preserve the encrypted file for later recovery instead of deleting user data.
        usingFallbackPreferences = true
        return context.getSharedPreferences("${PREFS_NAME}_fallback", Context.MODE_PRIVATE)
    }

    fun areDefaultRemindersEnabled(): Boolean = prefs.getBoolean("default_reminders", true)

    fun notificationPermissionRequested(): Boolean = prefs.getBoolean("notification_permission_requested", false)
    fun markNotificationPermissionRequested() { prefs.edit().putBoolean("notification_permission_requested", true).apply() }

    fun getDefaultReminderMinutes(): Int = prefs.getInt("default_reminder_minutes", 30).coerceIn(1, 1440)

    fun setDefaultReminderMinutes(minutes: Int) {
        prefs.edit().putInt("default_reminder_minutes", minutes.coerceIn(1, 1440)).apply()
    }

    fun setDefaultRemindersEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("default_reminders", enabled).apply()
    }

    // --- Real-Time Background Monitor & Continuous Usage Break Reminders ---

    fun isBackgroundMonitorEnabled(): Boolean =
        prefs.getBoolean(KEY_BG_MONITOR_ENABLED, false)

    fun setBackgroundMonitorEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BG_MONITOR_ENABLED, enabled).apply()
    }

    fun isContinuousBreakEnabled(): Boolean =
        prefs.getBoolean(KEY_CONTINUOUS_BREAK_ENABLED, true)

    fun setContinuousBreakEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONTINUOUS_BREAK_ENABLED, enabled).apply()
    }

    fun getContinuousBreakMinutes(): Int =
        prefs.getInt(KEY_CONTINUOUS_BREAK_MINUTES, DEFAULT_CONTINUOUS_BREAK_MINUTES).coerceIn(5, 240)

    fun setContinuousBreakMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_CONTINUOUS_BREAK_MINUTES, minutes.coerceIn(5, 240)).apply()
    }

    // --- Daily Screen-Time Budget ---

    fun isDailyBudgetEnabled(): Boolean =
        prefs.getBoolean(KEY_DAILY_BUDGET_ENABLED, false)

    fun setDailyBudgetEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DAILY_BUDGET_ENABLED, enabled).apply()
    }

    fun getDailyScreenBudgetMinutes(): Int =
        prefs.getInt(KEY_DAILY_BUDGET_MINUTES, DEFAULT_DAILY_BUDGET_MINUTES).coerceIn(15, 1440)

    fun setDailyScreenBudgetMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_DAILY_BUDGET_MINUTES, minutes.coerceIn(15, 1440)).apply()
    }

    fun wasBudgetWarnedToday(date: String): Boolean =
        prefs.getString(KEY_BUDGET_WARNED_DATE, null) == date

    fun markBudgetWarnedToday(date: String) {
        prefs.edit().putString(KEY_BUDGET_WARNED_DATE, date).apply()
    }

    fun wasBudgetExceededToday(date: String): Boolean =
        prefs.getString(KEY_BUDGET_EXCEEDED_DATE, null) == date

    fun markBudgetExceededToday(date: String) {
        prefs.edit().putString(KEY_BUDGET_EXCEEDED_DATE, date).apply()
    }

    // --- Focus Mode Distraction Shield & Strict Intervention ---

    fun isFocusShieldEnabled(): Boolean =
        prefs.getBoolean(KEY_FOCUS_SHIELD_ENABLED, true)

    fun setFocusShieldEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FOCUS_SHIELD_ENABLED, enabled).apply()
    }

    fun isStrictInterventionEnabled(): Boolean =
        prefs.getBoolean(KEY_STRICT_INTERVENTION_ENABLED, false)

    fun setStrictInterventionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STRICT_INTERVENTION_ENABLED, enabled).apply()
    }

    // --- Per-App Reminder Dedup & Snooze ---

    fun wasRemindedToday(packageName: String, date: String): Boolean =
        prefs.getString("reminded_$packageName", null) == date

    fun markRemindedToday(packageName: String, date: String) {
        prefs.edit().putString("reminded_$packageName", date).apply()
    }

    fun wasWarnedToday(packageName: String, date: String): Boolean =
        prefs.getString("warned_$packageName", null) == date

    fun markWarnedToday(packageName: String, date: String) {
        prefs.edit().putString("warned_$packageName", date).apply()
    }

    fun snoozeAppUntil(packageName: String, untilMillis: Long) {
        prefs.edit().putLong("snooze_$packageName", untilMillis).apply()
    }

    fun isAppSnoozed(packageName: String, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val until = prefs.getLong("snooze_$packageName", 0L)
        return until > nowMillis
    }

    // --- App Categories ---

    fun setAppCategory(packageName: String, category: AppCategory) {
        categoryCache[packageName] = category
        prefs.edit().putString(KEY_PREFIX_CATEGORY + packageName, category.name).apply()
    }

    fun resetAppCategory(packageName: String) {
        categoryCache.remove(packageName)
        prefs.edit().remove(KEY_PREFIX_CATEGORY + packageName).apply()
    }

    fun getAppCategory(packageName: String): AppCategory? {
        categoryCache[packageName]?.let { return it }
        val name = prefs.getString(KEY_PREFIX_CATEGORY + packageName, null) ?: return null
        return try {
            AppCategory.valueOf(name).also { categoryCache[packageName] = it }
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Invalid stored AppCategory '$name' for $packageName", e)
            null
        }
    }

    // --- Goals & Cached Widget Telemetry ---

    fun setDailyGoal(goal: Int) {
        prefs.edit().putInt(KEY_DAILY_GOAL, goal.coerceIn(0, 100)).apply()
    }

    fun getDailyGoal(): Int {
        return prefs.getInt(KEY_DAILY_GOAL, DEFAULT_DAILY_GOAL)
    }

    fun setLastFocusScore(score: Int) {
        prefs.edit().putInt(KEY_LAST_FOCUS_SCORE, score.coerceIn(0, 100)).apply()
    }

    fun getLastFocusScore(): Int? {
        val value = prefs.getInt(KEY_LAST_FOCUS_SCORE, -1)
        return value.takeIf { it in 0..100 }
    }

    fun clearLastFocusScore() {
        prefs.edit()
            .remove(KEY_LAST_FOCUS_SCORE)
            .remove(KEY_LAST_SCREEN_TIME_MILLIS)
            .remove(KEY_LAST_UNLOCK_COUNT)
            .apply()
    }

    fun setLastWidgetTelemetry(score: Int, screenTimeMillis: Long, unlockCount: Int) {
        prefs.edit()
            .putInt(KEY_LAST_FOCUS_SCORE, score.coerceIn(0, 100))
            .putLong(KEY_LAST_SCREEN_TIME_MILLIS, screenTimeMillis.coerceAtLeast(0L))
            .putInt(KEY_LAST_UNLOCK_COUNT, unlockCount.coerceAtLeast(0))
            .apply()
    }

    fun getLastScreenTimeMillis(): Long =
        prefs.getLong(KEY_LAST_SCREEN_TIME_MILLIS, -1L)

    fun getLastUnlockCount(): Int =
        prefs.getInt(KEY_LAST_UNLOCK_COUNT, -1)

    // --- Quiet Hours ---

    fun setQuietHoursEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_QUIET_HOURS_ENABLED, enabled).apply()
    }

    fun isQuietHoursEnabled(): Boolean {
        return prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, false)
    }

    fun setQuietHoursStart(hour: Int, minute: Int) {
        prefs.edit()
            .putInt(KEY_QUIET_HOURS_START_HOUR, hour.coerceIn(0, 23))
            .putInt(KEY_QUIET_HOURS_START_MIN, minute.coerceIn(0, 59))
            .apply()
    }

    fun getQuietHoursStart(): Pair<Int, Int> {
        return Pair(
            prefs.getInt(KEY_QUIET_HOURS_START_HOUR, 22),
            prefs.getInt(KEY_QUIET_HOURS_START_MIN, 0)
        )
    }

    fun setQuietHoursEnd(hour: Int, minute: Int) {
        prefs.edit()
            .putInt(KEY_QUIET_HOURS_END_HOUR, hour.coerceIn(0, 23))
            .putInt(KEY_QUIET_HOURS_END_MIN, minute.coerceIn(0, 59))
            .apply()
    }

    fun getQuietHoursEnd(): Pair<Int, Int> {
        return Pair(
            prefs.getInt(KEY_QUIET_HOURS_END_HOUR, 7),
            prefs.getInt(KEY_QUIET_HOURS_END_MIN, 0)
        )
    }

    /**
     * Checks whether the given LocalTime falls within the user's configured Quiet Hours window.
     * Supports overnight windows (e.g. 22:00 to 07:00) as well as same-day windows.
     */
    fun isWithinQuietHours(now: LocalTime = LocalTime.now()): Boolean {
        if (!isQuietHoursEnabled()) return false
        val (startH, startM) = getQuietHoursStart()
        val (endH, endM) = getQuietHoursEnd()
        val start = LocalTime.of(startH.coerceIn(0, 23), startM.coerceIn(0, 59))
        val end = LocalTime.of(endH.coerceIn(0, 23), endM.coerceIn(0, 59))

        return if (start == end) {
            true
        } else if (start < end) {
            !now.isBefore(start) && now.isBefore(end)
        } else {
            !now.isBefore(start) || now.isBefore(end)
        }
    }

    companion object {
        private const val TAG = "SettingsManager"
        private const val PREFS_NAME = "zentra_settings"
        private const val KEY_PREFIX_CATEGORY = "cat_"
        private const val KEY_DAILY_GOAL = "daily_goal"
        private const val KEY_LAST_FOCUS_SCORE = "last_focus_score"
        private const val KEY_LAST_SCREEN_TIME_MILLIS = "last_screen_time_millis"
        private const val KEY_LAST_UNLOCK_COUNT = "last_unlock_count"
        private const val KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled"
        private const val KEY_QUIET_HOURS_START_HOUR = "quiet_hours_start_h"
        private const val KEY_QUIET_HOURS_START_MIN = "quiet_hours_start_m"
        private const val KEY_QUIET_HOURS_END_HOUR = "quiet_hours_end_h"
        private const val KEY_QUIET_HOURS_END_MIN = "quiet_hours_end_m"

        private const val KEY_BG_MONITOR_ENABLED = "bg_monitor_enabled"
        private const val KEY_CONTINUOUS_BREAK_ENABLED = "continuous_break_enabled"
        private const val KEY_CONTINUOUS_BREAK_MINUTES = "continuous_break_minutes"
        private const val KEY_DAILY_BUDGET_ENABLED = "daily_budget_enabled"
        private const val KEY_DAILY_BUDGET_MINUTES = "daily_budget_minutes"
        private const val KEY_BUDGET_WARNED_DATE = "budget_warned_date"
        private const val KEY_BUDGET_EXCEEDED_DATE = "budget_exceeded_date"
        private const val KEY_FOCUS_SHIELD_ENABLED = "focus_shield_enabled"
        private const val KEY_STRICT_INTERVENTION_ENABLED = "strict_intervention_enabled"

        private const val DEFAULT_DAILY_GOAL = 80
        private const val DEFAULT_CONTINUOUS_BREAK_MINUTES = 30
        private const val DEFAULT_DAILY_BUDGET_MINUTES = 180

        private val LOCK = Any()

        @Volatile
        private var INSTANCE: SettingsManager? = null

        fun getInstance(context: Context): SettingsManager {
            return INSTANCE ?: synchronized(LOCK) {
                INSTANCE ?: SettingsManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
