package com.murmur.snap

import org.junit.Assert.*
import org.junit.Test

class SnapPressTest {
    private val keys = SnapPress(900)
    private fun event(t: Long, down: Long = t - 80) =
        "D/KEYLOG_PhoneWindowManagerExtImpl( 1000: 2100): ACTION_UP KEYCODE_ACTION_BUTTON_CLICK scanCode=735 eventTime=" +
            (t * 1000000) + " downTime=" + (down * 1000000)

    @Test fun duplicatesAndBounce() {
        assertTrue(keys.accept(event(1000), 1020))
        assertFalse(keys.accept(event(1000).replace("PhoneWindowManagerExtImpl", "Notify"), 1040))
        assertFalse(keys.accept(event(1200), 1200))
        assertTrue(keys.accept(event(2700, 1300), 2720))
    }

    @Test fun lockedOutStaleAndInvalidTimes() {
        assertFalse(keys.accept(event(950), 1100))
        assertFalse(keys.accept(event(1200), 10000))
        assertFalse(keys.accept(event(1200), 1000))
        assertFalse(keys.accept(event(1200, 1201), 1200))
        assertFalse(keys.accept(event(1200).substringBefore("downTime"), 1200))
    }

    @Test fun unrelatedEventsAreIgnored() {
        val e = event(1200)
        for (bad in listOf(e.replace("1000:", "10333:"), e.replace("735", "7350"),
            e.replace("ACTION_UP", "ACTION_DOWN"), e.replace("ACTION_BUTTON_CLICK", "VOLUME_UP"),
            e.replace("KEYLOG_", "OTHER_"))) assertFalse(keys.accept(bad, 1200))
        assertTrue(keys.accept(e.replace("1000:", "system:"), 1200))
    }
}
