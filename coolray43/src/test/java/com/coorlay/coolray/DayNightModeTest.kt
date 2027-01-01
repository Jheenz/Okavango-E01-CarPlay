package com.coorlay.coolray

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class DayNightModeTest {
    @Test fun scheduleAcrossMidnightUsesNightRange() {
        fun at(hour: Int, minute: Int = 0) = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
        }
        assertTrue(DayNightMode.scheduled(at(22), 7 * 60, 18 * 60))
        assertTrue(DayNightMode.scheduled(at(2), 7 * 60, 18 * 60))
        assertFalse(DayNightMode.scheduled(at(12), 7 * 60, 18 * 60))
    }

    @Test fun scheduleWithDaySpanningMidnightUsesCorrectRange() {
        fun at(hour: Int) = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, hour) }
        assertFalse(DayNightMode.scheduled(at(20), 8 * 60, 21 * 60))
        assertTrue(DayNightMode.scheduled(at(23), 8 * 60, 21 * 60))
    }
}
