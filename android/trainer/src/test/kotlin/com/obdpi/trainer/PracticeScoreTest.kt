package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PracticeScoreTest {
    @Test fun acceleratorScoreWeighsPositionsByTime() {
        val tracker = AccelTracker(reachMs = 400L, startedAt = 0L, position = 18.0)
        assertNull(tracker.score())
        tracker.add(5_000L, 26.0) // 5 s at 18 %, then 5 s at 26 %
        tracker.add(10_050L, 26.0)
        assertEquals(true, tracker.done)
        val score = tracker.score()!!
        assertEquals(10_000L, score.scoredMs)
        assertEquals(50, score.bandPercent)
        assertEquals(22.0, score.meanPercent, 1e-9)
        assertEquals(4.0, score.spreadPercent, 1e-9)
        assertEquals(20.0, score.errorPercent * score.errorPercent, 1e-9) // (2² + 6²) / 2
        assertEquals(1, score.exits)
    }

    @Test fun shareInTheBandRoundsDown() {
        val score = AccelScore(0L, 10_000L, 7_999L, 20.0, 0.0, 1)
        assertEquals(79, score.bandPercent)
        assertEquals(false, score.passed)
        assertEquals(true, score.copy(inBandMs = 8_000L).passed)
        assertEquals(false, score.copy(scoredMs = 5_000L, inBandMs = 5_000L).passed)
    }

    @Test fun scoresSavedBeforeThePatternWasKeptStayReadable() {
        val old = """{"reach_ms":850,"scored_ms":10000,"in_band_ms":8123,"mean_pct":21.0,"spread_pct":1.9,"exits":3}"""
        assertEquals(AccelScore(850L, 10_000L, 8_123L, 21.0, 1.9, 3), decodeScore(Exercise.ACCEL_HOLD, old))
    }

    @Test fun adviceNamesADirectionOnlyWhenTheFootWasInTheWrongPlace() {
        fun advice(mean: Double, exits: Int) = accelAdvice(AccelScore(0L, 10_000L, 7_000L, mean, 4.0, exits))
        assertEquals(R.string.coach_less_accel, advice(25.1, 1))
        assertEquals(R.string.coach_more_accel, advice(14.9, 1))
        assertEquals(R.string.coach_steady_foot, advice(24.0, 2))
        assertEquals(R.string.accel_no_exits, advice(20.0, 0))
    }

    @Test fun reactionTimeBecomesDistanceAtFiftyKilometresPerHour() {
        assertEquals(7, travelMetres(520L))
        assertEquals(14, travelMetres(1_000L))
    }

    @Test fun savedScoresRoundTripAndDamagedDataIsIgnored() {
        val scores = mapOf(
            Exercise.BRAKE_HOLD to listOf(BrakeHoldScore(2)),
            Exercise.BRAKE_REACTION to listOf(ReactionSeries(), ReactionSeries(listOf(400L, null, 612L), 2)),
            Exercise.ACCEL_HOLD to listOf(AccelScore(850L, 10_000L, 8_123L, 21.37, 1.9, 3, "1101")),
        )
        for ((exercise, saved) in scores) {
            saved.forEach { assertEquals(it, decodeScore(exercise, it.encode())) }
            for (text in listOf(null, "", "{", "[]", "{}", """{"releases":"x","tries_ms":["x"],"reach_ms":[]}""")) {
                assertNull(decodeScore(exercise, text))
            }
        }
        assertNull(decodeScore(null, BrakeHoldScore(0).encode()))
    }
}
