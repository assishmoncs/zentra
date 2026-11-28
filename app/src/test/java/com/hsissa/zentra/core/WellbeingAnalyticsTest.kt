package com.hsissa.zentra.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WellbeingAnalyticsTest {

    @Test
    fun computeDetailedScore_appliesUnlockPenaltyAndFocusBonus() {
        val breakdown = ScoreManager.computeDetailedScore(
            weightedScreenTimeMillis = 120 * 60_000L, // base = 93
            unlockCount = 80, // 20 excess * 0.25 = 5 penalty
            completedFocusMinutes = 50, // +4 bonus
            lateNightMillis = 0L
        )

        assertEquals(93, breakdown.baseScore)
        assertEquals(5, breakdown.unlockPenalty)
        assertEquals(4, breakdown.focusBonus)
        assertEquals(0, breakdown.lateNightPenalty)
        assertEquals(92, breakdown.finalScore)
        assertEquals("Mindful", breakdown.grade)
    }

    @Test
    fun computeDetailedScore_capsPenaltiesAndClampsToValidRange() {
        val breakdown = ScoreManager.computeDetailedScore(
            weightedScreenTimeMillis = 600 * 60_000L,
            unlockCount = 300,
            completedFocusMinutes = 0,
            lateNightMillis = 180 * 60_000L
        )

        assertEquals(15, breakdown.unlockPenalty)
        assertEquals(15, breakdown.lateNightPenalty)
        assertTrue(breakdown.finalScore in 0..100)
        assertEquals("Overloaded", breakdown.grade)
    }
}
