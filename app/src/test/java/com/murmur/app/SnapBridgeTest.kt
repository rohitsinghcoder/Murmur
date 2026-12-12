package com.murmur.app

import org.junit.Assert.*
import org.junit.Test

class SnapBridgeTest {
    @Test fun gateAcceptsDistinctSignalsAndRejectsDuplicatesOrBounce() {
        val gate = SnapSignalGate(debounceMs = 350L)
        assertTrue(gate.accept(seq = 1L, eventMs = 1000L))
        // Exact same sequence id (e.g., retry / duplicate delivery)
        assertFalse(gate.accept(seq = 1L, eventMs = 1000L))
        assertFalse(gate.accept(seq = 1L, eventMs = 2000L))
        // Bounce within 350ms
        assertFalse(gate.accept(seq = 2L, eventMs = 1200L))
        // Distinct press after debounce window
        assertTrue(gate.accept(seq = 3L, eventMs = 1500L))
    }

    @Test fun gateWorksWhenOnlyEventTimestampPresent() {
        val gate = SnapSignalGate(debounceMs = 350L)
        assertTrue(gate.accept(seq = -1L, eventMs = 5000L))
        assertFalse(gate.accept(seq = -1L, eventMs = 5100L))
        assertTrue(gate.accept(seq = -1L, eventMs = 5500L))
    }

    @Test fun metricsRecordPressToCreateFrameAndMicDurations() {
        SnapMetrics.markCreate(pressMs = 1000L, nowMs = 1045L)
        SnapMetrics.markFirstFrame(nowMs = 1090L)
        SnapMetrics.markMicStarted(nowMs = 1070L)
        // Subsequent marks within same session do not overwrite first frame / mic start
        SnapMetrics.markFirstFrame(nowMs = 1500L)
        SnapMetrics.markMicStarted(nowMs = 1600L)

        assertEquals(45L, SnapMetrics.lastPressToCreateMs)
        assertEquals(90L, SnapMetrics.lastPressToFrameMs)
        assertEquals(70L, SnapMetrics.lastPressToMicMs)
        assertEquals(45L, SnapMetrics.lastCreateToFrameMs)
        assertEquals(25L, SnapMetrics.lastCreateToMicMs)
        assertTrue(SnapMetrics.summary().contains("pressToFrameMs=90"))
    }
}
