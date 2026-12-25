package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReactionSeriesTest {
    @Test fun statisticsUseAnsweredCuesOnly() {
        val series = ReactionSeries(listOf(400L, null, 500L, 600L, 700L), falseStarts = 1)
        assertEquals(4, series.inTime)
        assertEquals(550L, series.averageMs)
        assertEquals(400L, series.bestMs)
        assertEquals(129L, series.spreadMs) // sqrt((150² + 50² + 50² + 150²) / 3)
    }

    @Test fun tooFewAnswersHaveNoStatistics() {
        assertNull(ReactionSeries(listOf(null)).averageMs)
        assertNull(ReactionSeries(listOf(null)).bestMs)
        assertNull(ReactionSeries(listOf(500L, null)).spreadMs)
    }
}
