package com.murmur.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class VoiceWaveTest {
    @Test fun voiceSpikesEaseInAndFadeSlower() {
        val rise = VoiceWave.smooth(0f, 1f, .05f)
        val fall = 1f - VoiceWave.smooth(1f, 0f, .05f)
        assertTrue(rise in .2f.. .45f)
        assertTrue(fall > 0f && fall < rise)
    }

    @Test fun smoothingIsFrameRateIndependent() {
        fun afterOneSecond(fps: Int): Float {
            var level = 1f
            repeat(fps) { level = VoiceWave.smooth(level, 0f, 1f / fps) }
            return level
        }
        assertEquals(afterOneSecond(60), afterOneSecond(120), .0001f)
    }

    @Test fun waveRemainsCenteredAndInsideView() {
        for (i in 0..100) for (layer in 0..2) for (level in listOf(0f, .35f, 1f)) {
            val x = i / 100f
            val h = VoiceWave.height(x, level, 1.55f, layer)
            assertEquals(h, VoiceWave.height(-x, level, 1.55f, layer), .0001f)
            assertTrue(abs(h) < 1f)
            if (i == 100) assertEquals(0f, h, .0001f)
        }
    }
}
