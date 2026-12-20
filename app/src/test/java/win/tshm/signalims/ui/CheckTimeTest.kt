package win.tshm.signalims.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CheckTimeTest {
    @Test fun ageClockWaitsForVisibleChanges() {
        assertEquals(60_000L, ageDelay(0))
        assertEquals(1L, ageDelay(59_999))
        assertEquals(59_999L, ageDelay(60_001))
        assertEquals(1L, ageDelay(3_599_999))
        assertEquals(3_600_000L, ageDelay(3_600_000))
        assertEquals(86_400_000L, ageDelay(86_400_000))
        assertEquals(Long.MAX_VALUE, ageDelay(-1))
    }
}
