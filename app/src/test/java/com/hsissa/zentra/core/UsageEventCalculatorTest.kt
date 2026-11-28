package com.hsissa.zentra.core

import com.hsissa.zentra.core.UsageEventCalculator.EVENT_ACTIVITY_PAUSED
import com.hsissa.zentra.core.UsageEventCalculator.EVENT_ACTIVITY_RESUMED
import com.hsissa.zentra.core.UsageEventCalculator.EVENT_ACTIVITY_STOPPED
import com.hsissa.zentra.core.UsageEventCalculator.EVENT_DEVICE_SHUTDOWN
import com.hsissa.zentra.core.UsageEventCalculator.EVENT_DEVICE_STARTUP
import com.hsissa.zentra.core.UsageEventCalculator.EVENT_KEYGUARD_HIDDEN
import com.hsissa.zentra.core.UsageEventCalculator.EVENT_KEYGUARD_SHOWN
import com.hsissa.zentra.core.UsageEventCalculator.EVENT_SCREEN_NON_INTERACTIVE
import com.hsissa.zentra.core.UsageEventCalculator.RawUsageEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsageEventCalculatorTest {

    @Test
    fun calculate_clampsUsageOnKeyguardShownAndCountsUnlocks() {
        val start = 0L
        val end = 60_000L * 60 // 60 min

        val events = listOf(
            RawUsageEvent("android", EVENT_KEYGUARD_HIDDEN, 5 * 60_000L),
            RawUsageEvent("com.instagram.android", EVENT_ACTIVITY_RESUMED, 5 * 60_000L),
            // Phone locked at 15 min without ACTIVITY_PAUSED — must stop counting!
            RawUsageEvent("android", EVENT_KEYGUARD_SHOWN, 15 * 60_000L),
            // Phone unlocked again at 45 min
            RawUsageEvent("android", EVENT_KEYGUARD_HIDDEN, 45 * 60_000L),
            RawUsageEvent("com.notion.id", EVENT_ACTIVITY_RESUMED, 45 * 60_000L),
            RawUsageEvent("com.notion.id", EVENT_ACTIVITY_STOPPED, 55 * 60_000L)
        )

        val result = UsageEventCalculator.calculate(
            preWindowEvents = emptyList(),
            windowEvents = events,
            startTime = start,
            endTime = end,
            isScreenCurrentlyActive = true
        )

        assertEquals(10 * 60_000L, result.appDurations["com.instagram.android"])
        assertEquals(10 * 60_000L, result.appDurations["com.notion.id"])
        assertEquals(2, result.unlockCount)
        assertEquals(1, result.appLaunchCounts["com.instagram.android"])
        assertEquals(1, result.appLaunchCounts["com.notion.id"])
    }

    @Test
    fun calculate_doesNotOvercountTrailingSessionWhenScreenInactive() {
        val start = 0L
        val end = 30 * 60_000L

        val events = listOf(
            RawUsageEvent("com.google.android.youtube", EVENT_ACTIVITY_RESUMED, 10 * 60_000L)
        )

        val inactiveResult = UsageEventCalculator.calculate(
            preWindowEvents = emptyList(),
            windowEvents = events,
            startTime = start,
            endTime = end,
            isScreenCurrentlyActive = false
        )

        assertEquals(null, inactiveResult.appDurations["com.google.android.youtube"])
        assertEquals(0L, inactiveResult.currentContinuousSessionMillis)
        assertNull(inactiveResult.currentForegroundPackage)

        val activeResult = UsageEventCalculator.calculate(
            preWindowEvents = emptyList(),
            windowEvents = events,
            startTime = start,
            endTime = end,
            isScreenCurrentlyActive = true
        )

        assertEquals(20 * 60_000L, activeResult.appDurations["com.google.android.youtube"])
        assertEquals(20 * 60_000L, activeResult.currentContinuousSessionMillis)
        assertEquals("com.google.android.youtube", activeResult.currentForegroundPackage)
    }

    @Test
    fun calculate_handlesPreWindowCarryoverAndAbruptReboot() {
        val start = 100 * 60_000L
        val end = 160 * 60_000L

        val preEvents = listOf(
            RawUsageEvent("com.slack", EVENT_ACTIVITY_RESUMED, 90 * 60_000L)
        )
        val windowEvents = listOf(
            // Slack carried over for 10 min until shutdown
            RawUsageEvent("android", EVENT_DEVICE_SHUTDOWN, 110 * 60_000L),
            RawUsageEvent("android", EVENT_DEVICE_STARTUP, 120 * 60_000L),
            RawUsageEvent("com.todoist", EVENT_ACTIVITY_RESUMED, 125 * 60_000L),
            RawUsageEvent("com.todoist", EVENT_ACTIVITY_PAUSED, 140 * 60_000L)
        )

        val result = UsageEventCalculator.calculate(
            preWindowEvents = preEvents,
            windowEvents = windowEvents,
            startTime = start,
            endTime = end,
            isScreenCurrentlyActive = false
        )

        assertEquals(10 * 60_000L, result.appDurations["com.slack"])
        assertEquals(15 * 60_000L, result.appDurations["com.todoist"])
    }

    @Test
    fun calculate_tracksLongestContinuousSessionAcrossScreenOff() {
        val start = 0L
        val end = 120 * 60_000L

        val events = listOf(
            RawUsageEvent("com.app.one", EVENT_ACTIVITY_RESUMED, 10 * 60_000L),
            RawUsageEvent("com.app.two", EVENT_ACTIVITY_RESUMED, 25 * 60_000L),
            RawUsageEvent("android", EVENT_SCREEN_NON_INTERACTIVE, 45 * 60_000L), // 35 min continuous
            RawUsageEvent("com.app.one", EVENT_ACTIVITY_RESUMED, 80 * 60_000L),
            RawUsageEvent("android", EVENT_SCREEN_NON_INTERACTIVE, 90 * 60_000L)  // 10 min continuous
        )

        val result = UsageEventCalculator.calculate(
            preWindowEvents = emptyList(),
            windowEvents = events,
            startTime = start,
            endTime = end,
            isScreenCurrentlyActive = false
        )

        assertEquals(35 * 60_000L, result.longestSessionMillis)
        assertEquals(25 * 60_000L, result.appDurations["com.app.one"])
        assertEquals(20 * 60_000L, result.appDurations["com.app.two"])
    }
}
