package com.obdpi.trainer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LearnerTest {
    @Test fun namesThatLookTheSameAreTheSame() {
        assertEquals("Đức Bình", cleanLearnerName("  Đức \t Bi\u0300nh\n"))
        assertEquals("", cleanLearnerName("   "))
    }

    @Test fun aNameMustBeNewAndNotEmpty() {
        val taken = listOf("Đức Bình", "P01")
        assertEquals(R.string.learner_name_missing, learnerNameError("", taken))
        assertEquals(R.string.learner_name_taken, learnerNameError("đức bình", taken))
        assertEquals(R.string.learner_name_taken, learnerNameError("p01", taken))
        assertNull(learnerNameError("P02", taken))
    }
}
