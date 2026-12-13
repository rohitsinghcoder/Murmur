package com.murmur.app

import org.junit.Assert.*
import org.junit.Test

class QuickPillTest {
    @Test fun levelsStayInsidePillAndRespondToAudio() {
        for (bar in 0..8) for (frame in 0..60) {
            val phase = (frame * Math.PI / 30).toFloat()
            val quiet = meterHeight(bar, 0f, 0f, phase)
            val loud = meterHeight(bar, 1f, 1f, phase)
            assertTrue(quiet > 0f && loud > quiet && loud < .46f)
            assertEquals(loud, meterHeight(bar, 2f, 2f, phase), .0001f)
        }
    }

    @Test fun quietInputStillMovesAndLoopsWithoutJumping() {
        val start = meterHeight(0, 0f, 0f, 0f)
        assertNotEquals(start, meterHeight(0, 0f, 0f, 1f), .001f)
        assertEquals(start, meterHeight(0, 0f, 0f, (2 * Math.PI).toFloat()), .0001f)
    }
}
