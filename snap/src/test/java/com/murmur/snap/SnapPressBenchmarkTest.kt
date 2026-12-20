package com.murmur.snap

import org.junit.Assert.assertTrue
import org.junit.Test

class SnapPressBenchmarkTest {

    @Test
    fun benchmarkSnapPressParsing() {
        val sampleLines = arrayOf(
            "D/KEYLOG_PhoneWindowManagerExtImpl( 1000:1234): interceptKeyBeforeQueueing: KeyEvent { action=ACTION_DOWN, keyCode=KEYCODE_ACTION_BUTTON_CLICK, scanCode=735, repeatCount=0, eventTime=500000000000, downTime=500000000000 }",
            "D/KEYLOG_Notify( 1000:1234): dispatchKeyEvent: KeyEvent { action=ACTION_UP, keyCode=KEYCODE_ACTION_BUTTON_CLICK, scanCode=735, repeatCount=0, eventTime=500120000000, downTime=500000000000 }",
            "I/ActivityTaskManager( 1000:1900): Displayed com.example.app/.MainActivity: +120ms",
            "D/KEYLOG_PhoneWindowManagerExtImpl(10603:5555): spoofed KeyEvent { action=ACTION_DOWN, keyCode=KEYCODE_ACTION_BUTTON_CLICK, scanCode=735, repeatCount=0, eventTime=500000000000, downTime=500000000000 }",
        )
        val iterations = 10_000
        // Warmup
        repeat(2) {
            val sp = SnapPress(startedMs = 1_000L)
            for (i in 0 until iterations) {
                sp.parse(sampleLines[i and 3], 500_000L)
                SnapPress.isSystemLogLine(sampleLines[i and 3], 10603)
            }
        }
        val times = LongArray(15)
        for (r in times.indices) {
            val sp = SnapPress(startedMs = 1_000L)
            val t0 = System.nanoTime()
            for (i in 0 until iterations) {
                sp.parse(sampleLines[i and 3], 500_000L)
                SnapPress.isSystemLogLine(sampleLines[i and 3], 10603)
            }
            times[r] = System.nanoTime() - t0
        }
        times.sort()
        val medianUs = times[times.size / 2] / 1_000.0
        println("BENCH_SNAP_PRESS_10K_US=${"%.1f".format(medianUs)}")
        assertTrue(medianUs >= 0.0)
    }
}
