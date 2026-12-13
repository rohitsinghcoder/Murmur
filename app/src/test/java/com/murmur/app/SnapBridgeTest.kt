package com.murmur.app

import org.junit.Assert.*
import org.junit.Test

class SnapBridgeTest {
    @Test fun slowerHandoffIsRetainedWhenTheNextPressIsFast() {
        SnapMetrics.markCreate(1000L, 1800L)
        SnapMetrics.markReady(2200L)
        SnapMetrics.markPosted(2300L)
        SnapMetrics.markHandoff(3000L)
        SnapMetrics.markMicStarted(3030L)
        val slow = AlertStartup(800, 1200, 1300, 2000, 2030)
        SnapMetrics.markCreate(5000L, 5020L)
        assertEquals(-1L, SnapMetrics.lastPressToMicMs)
        SnapMetrics.markReady(5025L)
        SnapMetrics.markMicStarted(5030L)
        SnapMetrics.markPosted(5040L)
        SnapMetrics.markHandoff(5072L)
        val fast = AlertStartup(20, 25, 40, 72, 30)
        assertTrue(SnapMetrics.summary().contains("latest=$fast slowest=$slow"))
    }

    @Test fun tileLaunchDoesNotGenerateFakeKeyTimings() {
        SnapMetrics.markCreate(-1L, 100L)
        SnapMetrics.markReady(110L)
        SnapMetrics.markPosted(130L)
        SnapMetrics.markHandoff(162L)
        assertTrue(SnapMetrics.summary().contains("latest=null"))
    }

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
