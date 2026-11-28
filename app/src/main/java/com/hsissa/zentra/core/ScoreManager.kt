package com.hsissa.zentra.core

import com.hsissa.zentra.R
import kotlin.math.roundToInt

/**
 * Computes the Focus / Digital Wellbeing score based on weighted screen time,
 * with an extended multi-factor breakdown for pickups, late-night use, and focus sessions.
 *
 * Base model (backward-compatible):
 * - No penalty under a healthy daily target (90 weighted minutes).
 * - Moderate penalty in the caution range (90–240 min at 0.25 pts/min).
 * - Steeper penalty for excessive usage (>240 min at 0.35 pts/min).
 */
object ScoreManager {

    data class WellbeingBreakdown(
        val baseScore: Int,
        val unlockPenalty: Int,
        val lateNightPenalty: Int,
        val focusBonus: Int,
        val finalScore: Int,
        val grade: String
    )

    fun averageDailyScore(summaries: List<com.hsissa.zentra.service.DailyUsageSummary>): Int? {
        val available = summaries.filter { it.isAvailable }
        return available.takeIf { it.isNotEmpty() }
            ?.map { computeScore(it.weightedScreenTimeMillis) }
            ?.average()?.roundToInt()
    }

    /**
     * Computes the score from weighted screen time in milliseconds.
     *
     * @param screenTimeMillis Weighted usage duration today in milliseconds.
     * @return Score in range [0, 100].
     */
    fun computeScore(screenTimeMillis: Long): Int {
        val minutes = screenTimeMillis.coerceAtLeast(0L) / 1000.0 / 60.0

        val penalty = when {
            minutes <= HEALTHY_LIMIT_MINUTES -> 0.0
            minutes <= CAUTION_LIMIT_MINUTES ->
                (minutes - HEALTHY_LIMIT_MINUTES) * CAUTION_PENALTY_PER_MINUTE
            else -> {
                val cautionPenalty =
                    (CAUTION_LIMIT_MINUTES - HEALTHY_LIMIT_MINUTES) * CAUTION_PENALTY_PER_MINUTE
                val excessPenalty =
                    (minutes - CAUTION_LIMIT_MINUTES) * EXCESS_PENALTY_PER_MINUTE
                cautionPenalty + excessPenalty
            }
        }

        return (MAX_SCORE - penalty).roundToInt().coerceIn(MIN_SCORE, MAX_SCORE)
    }

    /**
     * Computes a multi-factor digital wellbeing breakdown combining:
     * - Base weighted screen time score
     * - Compulsive pickup penalty (>60 unlocks/day, up to -15 pts)
     * - Late-night / quiet-hours usage penalty (up to -15 pts)
     * - Deep focus session bonus (+2 pts per 25m focused, up to +10 pts)
     */
    fun computeDetailedScore(
        weightedScreenTimeMillis: Long,
        unlockCount: Int = 0,
        completedFocusMinutes: Int = 0,
        lateNightMillis: Long = 0L
    ): WellbeingBreakdown {
        val baseScore = computeScore(weightedScreenTimeMillis)

        val excessUnlocks = (unlockCount - HEALTHY_UNLOCK_LIMIT).coerceAtLeast(0)
        val unlockPenalty = (excessUnlocks * UNLOCK_PENALTY_PER_PICKUP)
            .roundToInt()
            .coerceIn(0, MAX_UNLOCK_PENALTY)

        val lateNightMinutes = lateNightMillis.coerceAtLeast(0L) / 60_000.0
        val lateNightPenalty = (lateNightMinutes * LATE_NIGHT_PENALTY_PER_MIN)
            .roundToInt()
            .coerceIn(0, MAX_LATE_NIGHT_PENALTY)

        val focusBonus = ((completedFocusMinutes.coerceAtLeast(0) / 25.0) * 2.0)
            .roundToInt()
            .coerceIn(0, MAX_FOCUS_BONUS)

        val finalScore = (baseScore - unlockPenalty - lateNightPenalty + focusBonus)
            .coerceIn(MIN_SCORE, MAX_SCORE)

        val grade = when {
            finalScore >= 90 -> "Mindful"
            finalScore >= 75 -> "Balanced"
            finalScore >= 50 -> "Distracted"
            else -> "Overloaded"
        }

        return WellbeingBreakdown(
            baseScore = baseScore,
            unlockPenalty = unlockPenalty,
            lateNightPenalty = lateNightPenalty,
            focusBonus = focusBonus,
            finalScore = finalScore,
            grade = grade
        )
    }

    /**
     * Returns a feedback message string resource ID based on the computed score.
     */
    fun getFeedbackResId(score: Int): Int {
        return when {
            isHighScore(score) -> R.string.feedback_high
            isMidScore(score) -> R.string.feedback_mid
            else -> R.string.feedback_low
        }
    }

    fun isHighScore(score: Int): Boolean = score >= HIGH_SCORE_THRESHOLD

    fun isMidScore(score: Int): Boolean = score >= MID_SCORE_THRESHOLD

    private const val MIN_SCORE = 0
    private const val MAX_SCORE = 100
    private const val HEALTHY_LIMIT_MINUTES = 90.0
    private const val CAUTION_LIMIT_MINUTES = 240.0
    private const val CAUTION_PENALTY_PER_MINUTE = 0.25
    private const val EXCESS_PENALTY_PER_MINUTE = 0.35
    private const val HIGH_SCORE_THRESHOLD = 80
    private const val MID_SCORE_THRESHOLD = 50

    private const val HEALTHY_UNLOCK_LIMIT = 60
    private const val UNLOCK_PENALTY_PER_PICKUP = 0.25
    private const val MAX_UNLOCK_PENALTY = 15
    private const val LATE_NIGHT_PENALTY_PER_MIN = 0.25
    private const val MAX_LATE_NIGHT_PENALTY = 15
    private const val MAX_FOCUS_BONUS = 10
}
