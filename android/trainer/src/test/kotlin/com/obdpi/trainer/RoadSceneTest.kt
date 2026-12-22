package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun slotsShowWhereTimeWasLost() {
        val slots = BandSlots()
        slots.update(250, 250)
        slots.update(500, 250)
        slots.update(600, 350)
        assertEquals(listOf(true, false, true, null), (0..3).map { slots[it] })
    }

    @Test fun slotsStartOverWithANewHold() {
        val slots = BandSlots()
        slots.update(2_000, 2_000)
        slots.update(0, 0)
        assertNull(slots[0])
        slots.update(100, 0)
        assertEquals(false, slots[0])
    }

    @Test fun aFullHoldFillsEverySlot() {
        val slots = BandSlots()
        for (ms in 40L..ACCEL_SCORED_MS step 40) slots.update(ms, ms)
        assertEquals(List(slots.count) { true }, List(slots.count) { slots[it] })
    }
}
