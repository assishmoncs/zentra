package com.hsissa.zentra.core

/**
 * Pure, framework-independent single-pass calculator for Android UsageEvents.
 *
 * Designed for high accuracy and speed:
 * - Handles ACTIVITY_RESUMED (1), ACTIVITY_PAUSED (2), ACTIVITY_STOPPED (23)
 * - Handles SCREEN_INTERACTIVE (15), SCREEN_NON_INTERACTIVE (16)
 * - Handles KEYGUARD_SHOWN (17), KEYGUARD_HIDDEN (18)
 * - Handles DEVICE_SHUTDOWN (26), DEVICE_STARTUP (27)
 * - Prevents overcounting when the screen is off or locked at [endTime]
 * - Computes app durations, launch counts, device unlocks, longest continuous session,
 *   and current uninterrupted screen-on duration in a single O(N) pass.
 */
object UsageEventCalculator {

    const val EVENT_ACTIVITY_RESUMED = 1
    const val EVENT_ACTIVITY_PAUSED = 2
    const val EVENT_SCREEN_INTERACTIVE = 15
    const val EVENT_SCREEN_NON_INTERACTIVE = 16
    const val EVENT_KEYGUARD_SHOWN = 17
    const val EVENT_KEYGUARD_HIDDEN = 18
    const val EVENT_ACTIVITY_STOPPED = 23
    const val EVENT_DEVICE_SHUTDOWN = 26
    const val EVENT_DEVICE_STARTUP = 27

    /** Maximum gap between screen-off and screen-on that still counts as a single continuous session (2 min). */
    private const val CONTINUOUS_BREAK_RESET_MS = 2 * 60_000L

    data class RawUsageEvent(
        val packageName: String,
        val eventType: Int,
        val timestamp: Long
    )

    data class CalculationResult(
        val appDurations: Map<String, Long>,
        val appLaunchCounts: Map<String, Int>,
        val unlockCount: Int,
        val longestSessionMillis: Long,
        val currentContinuousSessionMillis: Long,
        val currentForegroundPackage: String?
    )

    /**
     * Computes exact usage metrics over [[startTime], [endTime]] using optional [preWindowEvents]
     * to determine which app (if any) was already in the foreground at [startTime].
     */
    fun calculate(
        preWindowEvents: List<RawUsageEvent>,
        windowEvents: List<RawUsageEvent>,
        startTime: Long,
        endTime: Long,
        isScreenCurrentlyActive: Boolean = true
    ): CalculationResult {
        if (endTime <= startTime) {
            return CalculationResult(
                appDurations = emptyMap(),
                appLaunchCounts = emptyMap(),
                unlockCount = 0,
                longestSessionMillis = 0L,
                currentContinuousSessionMillis = 0L,
                currentForegroundPackage = null
            )
        }

        var currentApp: String? = null
        var isLockedOrScreenOff = false
        var activeSessionStart: Long? = null

        // 1. Replay pre-window events to determine initial foreground state at startTime
        for (ev in preWindowEvents) {
            when (ev.eventType) {
                EVENT_ACTIVITY_RESUMED -> {
                    if (!isLockedOrScreenOff) {
                        currentApp = ev.packageName
                        if (activeSessionStart == null) activeSessionStart = ev.timestamp
                    }
                }
                EVENT_ACTIVITY_PAUSED, EVENT_ACTIVITY_STOPPED -> {
                    if (currentApp == ev.packageName) currentApp = null
                }
                EVENT_SCREEN_INTERACTIVE, EVENT_KEYGUARD_HIDDEN -> {
                    isLockedOrScreenOff = false
                    if (activeSessionStart == null) activeSessionStart = ev.timestamp
                }
                EVENT_SCREEN_NON_INTERACTIVE, EVENT_KEYGUARD_SHOWN,
                EVENT_DEVICE_SHUTDOWN, EVENT_DEVICE_STARTUP -> {
                    currentApp = null
                    isLockedOrScreenOff = true
                    activeSessionStart = null
                }
            }
        }

        val appDurations = mutableMapOf<String, Long>()
        val appLaunches = mutableMapOf<String, Int>()
        var lastTime = startTime
        var keyguardUnlockCount = 0
        var screenInteractiveCount = 0
        var longestSession = 0L

        // Continuous screen-on session tracking
        var continuousStart: Long? = if (!isLockedOrScreenOff && currentApp != null) startTime else null
        var lastScreenOffTime: Long? = null

        // 2. Single-pass walk over the requested window
        for (ev in windowEvents) {
            val now = ev.timestamp.coerceIn(startTime, endTime)

            if (ev.eventType == EVENT_DEVICE_STARTUP) {
                // Abrupt reboot recovery: discard any dangling foreground app prior to reboot
                currentApp = null
                isLockedOrScreenOff = true
                continuousStart = null
                lastScreenOffTime = now
                lastTime = maxOf(lastTime, now)
                continue
            }

            // Credit elapsed foreground duration up to this event
            if (currentApp != null && !isLockedOrScreenOff) {
                val delta = now - lastTime
                if (delta > 0L) {
                    val pkg = currentApp!!
                    appDurations[pkg] = (appDurations[pkg] ?: 0L) + delta
                }
            }

            when (ev.eventType) {
                EVENT_ACTIVITY_RESUMED -> {
                    if (currentApp != ev.packageName) {
                        appLaunches[ev.packageName] = (appLaunches[ev.packageName] ?: 0) + 1
                    }
                    currentApp = ev.packageName
                    isLockedOrScreenOff = false
                    if (continuousStart == null) {
                        continuousStart = if (lastScreenOffTime != null && (now - lastScreenOffTime!!) < CONTINUOUS_BREAK_RESET_MS) {
                            lastScreenOffTime
                        } else {
                            now
                        }
                    }
                }
                EVENT_ACTIVITY_PAUSED, EVENT_ACTIVITY_STOPPED -> {
                    if (currentApp == ev.packageName) {
                        currentApp = null
                    }
                }
                EVENT_KEYGUARD_HIDDEN -> {
                    keyguardUnlockCount++
                    isLockedOrScreenOff = false
                    if (continuousStart == null) {
                        continuousStart = now
                    }
                }
                EVENT_SCREEN_INTERACTIVE -> {
                    screenInteractiveCount++
                    isLockedOrScreenOff = false
                    if (continuousStart == null) {
                        continuousStart = if (lastScreenOffTime != null && (now - lastScreenOffTime!!) < CONTINUOUS_BREAK_RESET_MS) {
                            lastScreenOffTime
                        } else {
                            now
                        }
                    }
                }
                EVENT_SCREEN_NON_INTERACTIVE, EVENT_KEYGUARD_SHOWN, EVENT_DEVICE_SHUTDOWN -> {
                    currentApp = null
                    isLockedOrScreenOff = true
                    continuousStart?.let { start ->
                        val sessionLen = (now - start).coerceAtLeast(0L)
                        if (sessionLen > longestSession) longestSession = sessionLen
                    }
                    continuousStart = null
                    lastScreenOffTime = now
                }
            }

            lastTime = maxOf(lastTime, now)
        }

        // 3. Close trailing active session only if the screen is actually active/unlocked
        var trailingContinuous = 0L
        if (isScreenCurrentlyActive && !isLockedOrScreenOff) {
            if (currentApp != null) {
                val delta = endTime - lastTime
                if (delta > 0L) {
                    val pkg = currentApp!!
                    appDurations[pkg] = (appDurations[pkg] ?: 0L) + delta
                }
            }
            continuousStart?.let { start ->
                trailingContinuous = (endTime - start).coerceAtLeast(0L)
                if (trailingContinuous > longestSession) longestSession = trailingContinuous
            }
        }

        val unlockCount = if (keyguardUnlockCount > 0) keyguardUnlockCount else screenInteractiveCount

        return CalculationResult(
            appDurations = appDurations,
            appLaunchCounts = appLaunches,
            unlockCount = unlockCount,
            longestSessionMillis = longestSession,
            currentContinuousSessionMillis = trailingContinuous,
            currentForegroundPackage = if (isScreenCurrentlyActive && !isLockedOrScreenOff) currentApp else null
        )
    }
}
