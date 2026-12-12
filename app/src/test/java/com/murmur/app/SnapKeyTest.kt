package com.murmur.app

import org.junit.Assert.*
import org.junit.Test

class SnapKeyTest {
    private val side = SideKey(0, 704)
    private val another = SideKey(0, 705)

    @Test fun twoMatchingDistinctPressesConfirm() {
        val once = KeyTrial().press(side, 100L, 0)
        assertFalse(once.confirmed)
        val paired = once.press(side, 1100L, 0)
        assertTrue(paired.confirmed)
        assertEquals(side, paired.key)
        assertEquals(paired, paired.press(another, 2100L, 0))
    }

    @Test fun holdingOrBouncingDoesNotConfirm() {
        val once = KeyTrial().press(side, 1200L, 0)
        assertEquals(once, once.press(side, 1250L, 0))
        assertEquals(once, once.press(side, 2200L, 1))
        assertEquals(once, once.press(side, 3200L, 3))
    }

    @Test fun mismatchedScansRequireAnotherPress() {
        val trial = KeyTrial().press(side, 100L, 0).press(another, 900L, 0)
        assertFalse(trial.confirmed)
        assertEquals(another, trial.key)
        assertTrue(trial.press(another, 1900L, 0).confirmed)
    }

    @Test fun acceptsVendorCodesAndRejectsOrdinaryControls() {
        assertTrue(side.eligible(350, "KEYCODE_UNKNOWN"))
        assertTrue(SideKey(715, 0).eligible(350, "715"))
        assertTrue(SideKey(330, 0).eligible(350, "KEYCODE_ACTION_BUTTON_CLICK"))
        assertFalse(SideKey(0, 0).eligible(350, "KEYCODE_UNKNOWN"))
        assertFalse(SideKey(24, 115).eligible(350, "KEYCODE_VOLUME_UP"))
        assertFalse(SideKey(4, 158).eligible(350, "KEYCODE_BACK"))
        assertFalse(SideKey(29, 30).eligible(350, "KEYCODE_A"))
    }
}
