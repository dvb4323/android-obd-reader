package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Test

class RoadSceneTest {
    @Test fun carIsInsideTheFrameExactlyWhileThePedalIsInTheBand() {
        for (tenths in 0..1000) {
            val percent = tenths / 10.0
            // The frame leaves 6 units of air, less than half a percent of pedal travel.
            val inside = carX(percent) - 130 >= frameLeft + 5.9f && carX(percent) + 130 <= frameRight - 5.9f
            assertEquals("at $percent%", inAccelBand(percent), inside)
        }
    }

    @Test fun patternShowsWhereTimeWasLost() {
        val slots = BandSlots()
        slots.update(250, 250)
        slots.update(500, 250)
        slots.update(600, 350)
        assertEquals("101", slots.pattern)
    }

    @Test fun aFullHoldFillsEverySlot() {
        val slots = BandSlots()
        for (ms in 40L..ACCEL_SCORED_MS step 40) slots.update(ms, ms)
        assertEquals("1".repeat(40), slots.pattern)
    }
}
