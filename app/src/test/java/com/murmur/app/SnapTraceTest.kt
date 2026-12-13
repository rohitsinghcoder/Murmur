package com.murmur.app

import org.junit.Assert.*
import org.junit.Test

class SnapTraceTest {
    @Test fun lastMicReadStopsAtTheTailDeadline() {
        assertEquals(800, StopTail.samplesToRead(800, Long.MAX_VALUE, 1000L))
        assertEquals(800, StopTail.samplesToRead(800, 1100L, 1000L))
        assertEquals(160, StopTail.samplesToRead(800, 1010L, 1000L))
        assertEquals(0, StopTail.samplesToRead(800, 1000L, 1001L))
    }

    @Test fun onlyExplicitCustomSelectionUsesTheMurmurPill() {
        assertEquals(RecorderMode.System, RecorderMode.selected(enabled = true, system = true))
        assertEquals(RecorderMode.Custom, RecorderMode.selected(enabled = true, system = false))
        for (system in listOf(true, false)) assertEquals(RecorderMode.Bottom, RecorderMode.selected(false, system))
    }

    @Test fun processingKeepsTheNumericTimerThroughMinuteBoundaries() {
        assertEquals("00:00", frozenTimer(-10))
        assertEquals("00:06", frozenTimer(6999))
        assertEquals("01:00", frozenTimer(60000))
        assertEquals("05:00", frozenTimer(300000))
    }

    @Test fun durationKeepsTheLastSyllableAndShortensSilenceOnlyForExplicitQuickStops() {
        assertEquals(120L, StopTail.duration(true, 0L))
        assertEquals(120L, StopTail.duration(true, 149L))
        assertEquals(50L, StopTail.duration(true, 150L))
        assertEquals(220L, StopTail.duration(false, 1000L))
    }

    @Test fun onlyDurationsAreReportedAndRepeatStopsDoNotMoveTheOrigin() {
        val trace = SnapTrace(850000L, 1L, false, 2, 5, 12, 23)
        assertEquals(-1L, trace.sinceStop(850120L))
        trace.finish(860000L, 860017L)
        trace.finish(-1L, 860022L)
        assertEquals(52L, trace.sinceStop(860052L))
        assertTrue("stopDispatch=17" in trace.row())
        assertFalse("860000" in trace.row())
        assertEquals(25L, trace.elapsed(850025L))
    }

    @Test fun missingKeyTimestampDoesNotInventDispatchLatency() {
        val trace = SnapTrace(1000L, -1L, true, -1, -1, -1, 23)
        trace.finish(-1L, 2000L)
        assertTrue("stopDispatch=-1" in trace.row())
        assertEquals(50L, trace.sinceStop(2050L))
    }

    @Test fun independentWorstCasesAndLatestSurviveBoundedHistory() {
        val peaks = listOf("mic=1000 handoff=18 copied=100", "mic=10 handoff=800 copied=200",
            "mic=50 handoff=15 copied=5000")
        val samples = (1..60).map { "mic=$it handoff=50 copied=300" }
        val result = (peaks + samples).fold(emptyList<String>()) { rows, sample ->
            SnapTrace.retain(rows + sample)
        }
        assertEquals(24, result.size)
        assertEquals(peaks, result.take(3))
        assertEquals(samples.takeLast(21), result.drop(3))
    }
}
