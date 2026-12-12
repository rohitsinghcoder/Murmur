package com.murmur.snap

import org.junit.Assert.*
import org.junit.Test

class SnapPressTest {
    private val keys = SnapPress(900)

    private fun event(
        t: Long,
        down: Long = t,
        action: String = "ACTION_DOWN",
        tag: String = "PhoneWindowManagerExtImpl",
        repeat: Int? = null,
    ): String {
        val rep = repeat?.let { " repeatCount=$it" }.orEmpty()
        return "D/KEYLOG_$tag( 1000: 2100): $action KEYCODE_ACTION_BUTTON_CLICK scanCode=735 " +
            "eventTime=${t * 1000000} downTime=${down * 1000000}$rep"
    }

    @Test fun triggersImmediatelyOnDownAndIgnoresMatchingUpAndDuplicates() {
        val first = keys.parse(event(1000, down = 1000, action = "ACTION_DOWN"), 1005)
        assertNotNull(first)
        assertTrue(first!!.isDown)
        assertEquals(1000L, first.eventMs)

        // Duplicate tag for the same ACTION_DOWN
        assertNull(keys.parse(event(1000, down = 1000, action = "ACTION_DOWN", tag = "Notify"), 1010))
        // Matching ACTION_UP release (even after holding for 1.5s) must NOT double-trigger
        assertNull(keys.parse(event(2500, down = 1000, action = "ACTION_UP"), 2505))
        // Key repeat while held must NOT trigger
        assertNull(keys.parse(event(1500, down = 1000, action = "ACTION_DOWN", repeat = 1), 1505))

        // Next distinct press triggers cleanly
        val second = keys.parse(event(3000, down = 3000, action = "ACTION_DOWN"), 3010)
        assertNotNull(second)
        assertTrue(second!!.isDown)
    }

    @Test fun actionUpFallbackStillWorksWhenDownNotLogged() {
        val up = keys.parse(event(1080, down = 1000, action = "ACTION_UP"), 1090)
        assertNotNull(up)
        assertFalse(up!!.isDown)
        assertFalse(keys.accept(event(1080, down = 1000, action = "ACTION_UP", tag = "Notify"), 1100))
        assertFalse(keys.accept(event(1300, down = 1220, action = "ACTION_UP"), 1310))
        assertTrue(keys.accept(event(2700, down = 2620, action = "ACTION_UP"), 2720))
    }

    @Test fun lockedOutStaleAndInvalidTimes() {
        assertFalse(keys.accept(event(950, down = 850, action = "ACTION_UP"), 1100))
        assertFalse(keys.accept(event(1200, down = 1200), 10000))
        assertFalse(keys.accept(event(1200, down = 1200), 900))
        assertFalse(keys.accept(event(1200, down = 1201), 1200))
        assertFalse(keys.accept(event(1200).substringBefore("downTime"), 1200))
        // Small clock rounding skew (-15ms) is tolerated
        assertTrue(keys.accept(event(1200, down = 1200), 1185))
    }

    @Test fun unrelatedEventsAreIgnored() {
        val e = event(1200, down = 1200)
        for (bad in listOf(
            e.replace("1000:", "10333:"),
            e.replace("735", "7350"),
            e.replace("ACTION_DOWN", "ACTION_MULTIPLE"),
            e.replace("ACTION_BUTTON_CLICK", "VOLUME_UP"),
            e.replace("KEYLOG_", "OTHER_"),
        )) assertFalse(keys.accept(bad, 1200))
        assertTrue(keys.accept(e.replace("1000:", "system:"), 1200))
    }

    @Test fun systemLogLineVerificationRejectsSelfOnlyAndHeaders() {
        assertTrue(SnapPress.isSystemLogLine("W/ProcessStats( 1000: 4087): msg", 10603))
        assertTrue(SnapPress.isSystemLogLine("I/ActivityManager(system: 4087): msg", 10603))
        assertFalse(SnapPress.isSystemLogLine("--------- beginning of system", 10603))
        assertFalse(SnapPress.isSystemLogLine("D/MurmurKey(10603: 9999): self log", 10603))
        assertFalse(SnapPress.isSystemLogLine("I/SomeApp(10321: 1234): user app", 10603))
        assertFalse(SnapPress.isSystemLogLine("", 10603))
    }
}
