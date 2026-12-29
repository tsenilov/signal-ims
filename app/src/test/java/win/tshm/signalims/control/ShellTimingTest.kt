package win.tshm.signalims.control

import org.junit.Assert.*
import org.junit.Test

class ShellTimingTest {
    @Test fun timingUsesOnlyDurations() {
        val raw = "private\nTOOL_MS 10080 10120\nSHELL_SEC 10.00 10.15\n"
        assertEquals("startupShell launchMs=80 workMs=40 exitMs=30 transportMs=50", shellDurations(raw, 200))
        assertNull(shellDurations(raw + raw, 200))
        assertNull(shellDurations(raw.replace("10080", "secret"), 200))
        assertNull(shellDurations(raw, 20))
        assertNull(shellDurations("", 200))
    }
}
