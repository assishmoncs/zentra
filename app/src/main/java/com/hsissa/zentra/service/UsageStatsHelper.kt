package com.hsissa.zentra.service

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import com.hsissa.zentra.core.SettingsManager
import com.hsissa.zentra.core.UsageEventCalculator
import com.hsissa.zentra.util.TimeFormatter
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * High-performance UsageStatsManager facade.
 *
 * Optimizations:
 * - Delegates event-stream math to [UsageEventCalculator] (handles KEYGUARD_SHOWN/HIDDEN,
 *   ACTIVITY_STOPPED, SCREEN_NON_INTERACTIVE, DEVICE_SHUTDOWN/STARTUP, and live screen-state guard).
 * - Uses a 6-hour bounded pre-window lookback instead of 24 hours for fast IPC reads.
 * - Caches today's snapshot for 15 seconds in memory to eliminate redundant Binder IPC across
 *   Dashboard, Insights, Widget, and Background Monitor.
 * - Provides [getCurrentForegroundPackage] for ultra-fast (<5ms) foreground checks in
 *   [UsageMonitorService].
 */
object UsageStatsHelper {

    private const val TAG = "UsageStatsHelper"
    private const val CACHE_TTL_MILLIS = 15_000L
    private const val PRE_WINDOW_LOOKBACK_MILLIS = 6 * 60 * 60 * 1000L
    private const val FOREGROUND_LOOKBACK_MILLIS = 5 * 60 * 1000L

    private val appNameCache = ConcurrentHashMap<String, String>()
    private val systemAppCache = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var cachedTodayResult: TodayUsageResult? = null

    @Volatile
    private var cachedTodayTimestamp: Long = 0L

    @Volatile
    private var cachedLauncherPackage: String? = null

    /** Invalidates the short-TTL in-memory snapshot (call after category changes or force refresh). */
    fun invalidateCache() {
        cachedTodayResult = null
        cachedTodayTimestamp = 0L
    }

    /**
     * Returns true if the PACKAGE_USAGE_STATS permission has been granted.
     * Avoids synchronous UsageStatsManager IPC queries when called on the UI thread.
     */
    fun hasUsagePermission(context: Context): Boolean {
        val appOps = (context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }

        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Returns true when the device screen is on AND unlocked.
     */
    fun isScreenInteractiveAndUnlocked(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = powerManager?.isInteractive ?: true
        val locked = keyguardManager?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    /**
     * Ultra-fast query (scans only the last 5 minutes of events) to identify the active foreground app.
     */
    fun getCurrentForegroundPackage(context: Context): String? {
        if (!hasUsagePermission(context) || !isScreenInteractiveAndUnlocked(context)) return null
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
            val now = System.currentTimeMillis()
            val events = readRawEvents(usm, now - FOREGROUND_LOOKBACK_MILLIS, now)
            var current: String? = null
            for (ev in events) {
                when (ev.eventType) {
                    UsageEventCalculator.EVENT_ACTIVITY_RESUMED -> current = ev.packageName
                    UsageEventCalculator.EVENT_ACTIVITY_PAUSED,
                    UsageEventCalculator.EVENT_ACTIVITY_STOPPED -> {
                        if (current == ev.packageName) current = null
                    }
                    UsageEventCalculator.EVENT_SCREEN_NON_INTERACTIVE,
                    UsageEventCalculator.EVENT_KEYGUARD_SHOWN,
                    UsageEventCalculator.EVENT_DEVICE_SHUTDOWN -> current = null
                }
            }
            current
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query current foreground package", e)
            null
        }
    }

    /**
     * Fetches today's usage summary with short-TTL caching for fast repeated access.
     */
    fun getTodaySummaryResult(context: Context, forceRefresh: Boolean = false): TodayUsageResult {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val cached = cachedTodayResult
            if (cached != null && (now - cachedTodayTimestamp) < CACHE_TTL_MILLIS) {
                return cached
            }
        }
        val fresh = getSummaryResultForDays(context, 1)
        if (fresh is TodayUsageResult.Success) {
            cachedTodayResult = fresh
            cachedTodayTimestamp = now
        }
        return fresh
    }

    /**
     * Fetches usage summary for the last N days.
     */
    fun getSummaryResultForDays(context: Context, daysCount: Int): TodayUsageResult {
        if (!hasUsagePermission(context)) return TodayUsageResult.Error

        return try {
            val usageStatsManager =
                context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                    ?: return TodayUsageResult.Error

            val zoneId = ZoneId.systemDefault()
            val startLocalDate = LocalDate.now(zoneId).minusDays((daysCount - 1).coerceAtLeast(0).toLong())
            val startTime = startLocalDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
            val now = System.currentTimeMillis()

            val packageManager = context.packageManager
            val launcherPackage = getLauncherPackageName(packageManager)

            val aggregatedStats = mutableMapOf<String, Long>()
            var launchCounts: Map<String, Int> = emptyMap()
            var unlockCount = 0
            var longestSessionMillis = 0L
            var continuousSessionMillis = 0L

            if (daysCount == 1) {
                // For today, use the single-pass event engine for exact midnight alignment & telemetry.
                val preEvents = readRawEvents(usageStatsManager, startTime - PRE_WINDOW_LOOKBACK_MILLIS, startTime)
                val todayEvents = readRawEvents(usageStatsManager, startTime, now)
                val calc = UsageEventCalculator.calculate(
                    preWindowEvents = preEvents,
                    windowEvents = todayEvents,
                    startTime = startTime,
                    endTime = now,
                    isScreenCurrentlyActive = isScreenInteractiveAndUnlocked(context)
                )
                aggregatedStats.putAll(calc.appDurations)
                launchCounts = calc.appLaunchCounts
                unlockCount = calc.unlockCount
                longestSessionMillis = calc.longestSessionMillis
                continuousSessionMillis = calc.currentContinuousSessionMillis
            } else {
                // For multi-day ranges, use queryAndAggregate which is fast for historical totals.
                usageStatsManager.queryAndAggregateUsageStats(startTime, now).forEach { (pkg, stats) ->
                    aggregatedStats[pkg] = stats.totalTimeInForeground
                }
            }

            val usageList = aggregatedStats.asSequence()
                .map { (packageName, totalTime) ->
                    val appName = resolveAppName(packageManager, packageName)
                    val isSystemOrLauncher = isSystemOrLauncherPackage(
                        packageManager,
                        packageName,
                        launcherPackage
                    )

                    AppUsageInfo(
                        packageName = packageName,
                        appName = appName,
                        totalTimeMillis = totalTime,
                        category = if (isSystemOrLauncher) AppCategory.SYSTEM else getCategory(context, packageName),
                        launchCount = launchCounts[packageName] ?: 0
                    )
                }
                .filter { it.packageName != context.packageName }
                .filter { it.totalTimeMillis > 0 }
                .sortedByDescending { it.totalTimeMillis }
                .toList()

            val nonSystemUsage = usageList.filter { it.category != AppCategory.SYSTEM }
            val totalAppLaunches = nonSystemUsage.sumOf { it.launchCount }

            val summary = DailyUsageSummary(
                totalScreenTimeMillis = usageList.sumOf { it.totalTimeMillis },
                weightedScreenTimeMillis = nonSystemUsage.sumOf { (it.totalTimeMillis * it.category.scoreWeight).toLong() },
                topApps = nonSystemUsage.take(MAX_TOP_APPS),
                fullUsageList = nonSystemUsage,
                dayTimestamp = startTime,
                unlockCount = unlockCount,
                appLaunchCount = totalAppLaunches,
                longestSessionMillis = longestSessionMillis,
                continuousSessionMillis = continuousSessionMillis
            )

            if (summary.totalScreenTimeMillis > 0L || summary.topApps.isNotEmpty()) {
                TodayUsageResult.Success(summary)
            } else {
                val isUnexpected = (now - startTime) > UNEXPECTED_EMPTY_THRESHOLD_MILLIS
                TodayUsageResult.Empty(summary, isUnexpected)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException querying usage stats", e)
            TodayUsageResult.Error
        } catch (e: RuntimeException) {
            Log.e(TAG, "RuntimeException querying usage stats", e)
            TodayUsageResult.Error
        }
    }

    /**
     * Fetches daily usage summary for a specific day.
     */
    fun getSummaryForDay(context: Context, dayStart: Long, dayEnd: Long): DailyUsageSummary {
        if (!hasUsagePermission(context)) return DailyUsageSummary.EMPTY.copy(dayTimestamp = dayStart)

        return try {
            val usageStatsManager =
                context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                    ?: return DailyUsageSummary.EMPTY.copy(dayTimestamp = dayStart)
            val packageManager = context.packageManager
            val launcherPackage = getLauncherPackageName(packageManager)

            val isToday = dayEnd >= System.currentTimeMillis() - 60_000L
            val preEvents = readRawEvents(usageStatsManager, dayStart - PRE_WINDOW_LOOKBACK_MILLIS, dayStart)
            val dayEvents = readRawEvents(usageStatsManager, dayStart, dayEnd)
            val calc = UsageEventCalculator.calculate(
                preWindowEvents = preEvents,
                windowEvents = dayEvents,
                startTime = dayStart,
                endTime = dayEnd,
                isScreenCurrentlyActive = if (isToday) isScreenInteractiveAndUnlocked(context) else false
            )

            val aggregatedStats = calc.appDurations
            if (aggregatedStats.isEmpty()) return DailyUsageSummary.EMPTY.copy(dayTimestamp = dayStart)

            val nonSystemUsage = aggregatedStats.filter { (pkg, time) ->
                time > 0 &&
                    pkg != context.packageName &&
                    !isSystemOrLauncherPackage(packageManager, pkg, launcherPackage)
            }

            val totalScreenTime = aggregatedStats.entries.asSequence()
                .filter { it.key != context.packageName && it.value > 0 }
                .sumOf { it.value }

            val topAppsList = nonSystemUsage.entries
                .map { (pkg, time) ->
                    val appName = resolveAppName(packageManager, pkg)
                    AppUsageInfo(
                        packageName = pkg,
                        appName = appName,
                        totalTimeMillis = time,
                        category = getCategory(context, pkg),
                        launchCount = calc.appLaunchCounts[pkg] ?: 0
                    )
                }
                .sortedByDescending { it.totalTimeMillis }
                .take(MAX_TOP_APPS)

            DailyUsageSummary(
                totalScreenTimeMillis = totalScreenTime,
                weightedScreenTimeMillis = nonSystemUsage.entries.sumOf { (pkg, time) ->
                    (time * getCategory(context, pkg).scoreWeight).toLong()
                },
                topApps = topAppsList,
                dayTimestamp = dayStart,
                unlockCount = calc.unlockCount,
                appLaunchCount = nonSystemUsage.keys.sumOf { calc.appLaunchCounts[it] ?: 0 },
                longestSessionMillis = calc.longestSessionMillis,
                continuousSessionMillis = calc.currentContinuousSessionMillis
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to compute summary for dayStart=$dayStart", e)
            DailyUsageSummary.EMPTY.copy(dayTimestamp = dayStart)
        }
    }

    private fun readRawEvents(
        usm: UsageStatsManager,
        startTime: Long,
        endTime: Long
    ): List<UsageEventCalculator.RawUsageEvent> {
        if (endTime <= startTime) return emptyList()
        val usageEvents = usm.queryEvents(startTime, endTime) ?: return emptyList()
        val list = ArrayList<UsageEventCalculator.RawUsageEvent>(128)
        val event = UsageEvents.Event()
        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            val type = event.eventType
            if (type == UsageEventCalculator.EVENT_ACTIVITY_RESUMED ||
                type == UsageEventCalculator.EVENT_ACTIVITY_PAUSED ||
                type == UsageEventCalculator.EVENT_ACTIVITY_STOPPED ||
                type == UsageEventCalculator.EVENT_SCREEN_INTERACTIVE ||
                type == UsageEventCalculator.EVENT_SCREEN_NON_INTERACTIVE ||
                type == UsageEventCalculator.EVENT_KEYGUARD_SHOWN ||
                type == UsageEventCalculator.EVENT_KEYGUARD_HIDDEN ||
                type == UsageEventCalculator.EVENT_DEVICE_SHUTDOWN ||
                type == UsageEventCalculator.EVENT_DEVICE_STARTUP
            ) {
                list.add(
                    UsageEventCalculator.RawUsageEvent(
                        packageName = event.packageName ?: "",
                        eventType = type,
                        timestamp = event.timeStamp
                    )
                )
            }
        }
        return list
    }

    fun resolveAppName(context: Context, packageName: String): String =
        resolveAppName(context.packageManager, packageName)

    private fun isSystemOrLauncherPackage(
        packageManager: PackageManager,
        packageName: String,
        launcherPackage: String?
    ): Boolean {
        return isSystemApp(packageManager, packageName) ||
            packageName == launcherPackage ||
            packageName == "com.android.systemui" ||
            packageName == "android" ||
            packageName.lowercase().contains("launcher") ||
            packageName == "com.google.android.googlequicksearchbox"
    }

    private fun isSystemApp(pm: PackageManager, packageName: String): Boolean {
        return systemAppCache.getOrPut(packageName) {
            try {
                if (packageName == "com.android.settings") {
                    false
                } else {
                    pm.getLaunchIntentForPackage(packageName) == null
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to check launcher intent for $packageName", e)
                true
            }
        }
    }

    private fun resolveAppName(packageManager: PackageManager, packageName: String): String {
        return appNameCache.getOrPut(packageName) {
            try {
                val appInfo = packageManager.getApplicationInfo(packageName, 0)
                packageManager.getApplicationLabel(appInfo).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                packageName
            }
        }
    }

    private fun getLauncherPackageName(packageManager: PackageManager): String? {
        cachedLauncherPackage?.let { return it }
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
            addCategory(android.content.Intent.CATEGORY_HOME)
        }
        val resolveInfo = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        return resolveInfo?.activityInfo?.packageName?.also { cachedLauncherPackage = it }
    }

    fun getCategory(context: Context, packageName: String): AppCategory {
        return SettingsManager.getInstance(context).getAppCategory(packageName)
            ?: when {
                PRODUCTIVE_PACKAGES.any { packageName.contains(it) } -> AppCategory.PRODUCTIVE
                DISTRACTING_PACKAGES.any { packageName.contains(it) } -> AppCategory.DISTRACTING
                else -> AppCategory.NEUTRAL
            }
    }

    private val PRODUCTIVE_PACKAGES = setOf(
        "com.google.android.apps.docs",
        "com.google.android.apps.sheets",
        "com.google.android.apps.slides",
        "com.microsoft.office",
        "com.microsoft.teams",
        "com.slack",
        "com.todoist",
        "com.notion.id",
        "md.obsidian",
        "com.evernote",
        "org.coursera.android",
        "com.duolingo",
        "com.google.android.calendar",
        "com.google.android.gm",
        "com.github.android",
        "com.termux",
        "com.amazon.kindle",
        "com.anki",
        "com.ticktick.task"
    )

    private val DISTRACTING_PACKAGES = setOf(
        "com.instagram.android",
        "com.instagram.barcelona", // Threads
        "com.facebook.katana",
        "com.twitter.android",
        "com.zhiliaoapp.musically", // TikTok
        "com.ss.android.ugc.trill", // TikTok alt
        "com.snapchat.android",
        "com.google.android.youtube",
        "com.netflix.mediaclient",
        "com.reddit.frontpage",
        "com.valvesoftware.android.steam.community",
        "com.discord",
        "com.whatsapp",
        "tv.twitch.android.app",
        "com.pinterest",
        "org.telegram.messenger"
    )

    private const val MAX_TOP_APPS = 3
    private const val UNEXPECTED_EMPTY_THRESHOLD_MILLIS = 15 * 60 * 1000L
}

sealed class TodayUsageResult {
    data class Success(val summary: DailyUsageSummary) : TodayUsageResult()
    data class Empty(val summary: DailyUsageSummary, val isUnexpected: Boolean) : TodayUsageResult()
    data object Error : TodayUsageResult()
}

data class DailyUsageSummary(
    val totalScreenTimeMillis: Long,
    val weightedScreenTimeMillis: Long,
    val topApps: List<AppUsageInfo>,
    val fullUsageList: List<AppUsageInfo> = emptyList(),
    val dayTimestamp: Long = 0L,
    val isAvailable: Boolean = true,
    val unlockCount: Int = 0,
    val appLaunchCount: Int = 0,
    val longestSessionMillis: Long = 0L,
    val continuousSessionMillis: Long = 0L
) {
    companion object {
        val EMPTY = DailyUsageSummary(
            totalScreenTimeMillis = 0L,
            weightedScreenTimeMillis = 0L,
            topApps = emptyList(),
            fullUsageList = emptyList(),
            isAvailable = false
        )
    }
}

/**
 * Simple data class representing one app's usage info.
 * Annotated with @Keep and @SerializedName to remain safe under R8 obfuscation.
 */
@Keep
data class AppUsageInfo(
    @SerializedName("packageName") val packageName: String,
    @SerializedName("appName") val appName: String,
    @SerializedName("totalTimeMillis") val totalTimeMillis: Long,
    @SerializedName("category") val category: AppCategory = AppCategory.NEUTRAL,
    @SerializedName("launchCount") val launchCount: Int = 0
) {
    /** Convenience property: total usage time in minutes. */
    val totalTimeMinutes: Long get() = totalTimeMillis / 1000 / 60

    /** Formatted string like "1h 23m" or "45m". */
    val formattedTime: String
        get() = TimeFormatter.formatMillis(totalTimeMillis)
}

@Keep
enum class AppCategory(val displayName: String, val scoreWeight: Double) {
    @SerializedName("PRODUCTIVE") PRODUCTIVE("Productive", 0.2),
    @SerializedName("NEUTRAL") NEUTRAL("Neutral", 1.0),
    @SerializedName("DISTRACTING") DISTRACTING("Distracting", 2.0),
    @SerializedName("SYSTEM") SYSTEM("System", 0.0)
}
