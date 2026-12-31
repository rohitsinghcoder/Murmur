package com.murmur.app

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SnapTraceTest {
    @Test fun keyboardCreditsOnlyConfirmedSilenceOnManualFinish() {
        assertEquals(220L, StopTail.duration(false, 80, true))
        assertEquals(120L, StopTail.duration(false, 100, true))
        assertEquals(0L, StopTail.duration(false, 220, true))
        assertEquals(220L, StopTail.duration(true, 500, false))
    }

    @Test fun noPreviewStallsHaveBoundedWaits() {
        assertNull(Gemini.emptyTurnRetryMs(0))
        for (ms in listOf(1L, 3999L, 4000L, 29999L, 30000L, 300000L)) {
            assertTrue(Gemini.emptyTurnRetryMs(ms)!! < Gemini.liveFinishTimeoutMs(ms))
        }
    }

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

    @Test fun checkmarkAndClipboardCompletionAreMeasuredSeparately() {
        val trace = SnapTrace(1000L, 1L, false, 3, 6, 12, 30)
        trace.finish(4000L, 4005L)
        trace.checkPosted = trace.sinceStop(4890L)
        trace.copied = trace.sinceStop(4880L)
        assertTrue("pillOff=-1 " in trace.row())
        assertTrue("checkPosted=890 " in trace.row())
        assertTrue("copied=880 " in trace.row())
    }

    @Test fun durationKeepsTheLastSyllableAndShortensSilenceOnlyForExplicitQuickStops() {
        assertEquals(120L, StopTail.duration(true, 0L))
        assertEquals(120L, StopTail.duration(true, 40L))
        assertEquals(60L, StopTail.duration(true, 100L))
        assertEquals(10L, StopTail.duration(true, 150L))
        assertEquals(0L, StopTail.duration(true, 160L))
        assertEquals(0L, StopTail.duration(true, 350L))
        assertEquals(0L, StopTail.duration(true, 1000L))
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

    @get:Rule val temp = TemporaryFolder()

    @Test fun allSamplesSurviveWithinNinetyUtcDaysAndExpireTogether() {
        val dir = temp.newFolder()
        val archive = SnapArchive(dir)
        archive.append("copied=5000", 10)
        repeat(100) { archive.append("copied=$it", 11) }
        archive.append("copied=200", 100)
        val rows = mutableListOf<Pair<Long, String>>()
        SnapArchive(dir).forEach(90, 100) { age, row -> rows += age to row }
        assertEquals(101, rows.size)
        assertEquals(89L to "copied=0", rows.first())
        assertEquals(0L to "copied=200", rows.last())
        assertFalse(dir.resolve("10").exists())
        rows.clear()
        archive.forEach(1, 100) { age, row -> rows += age to row }
        assertEquals(listOf(0L to "copied=200"), rows)
        archive.forEach(90, 190) { _, _ -> fail("Expired row") }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun reportSeparatesLongCopiesFromEmptyStopsAndSkipsMissingDurations() {
        val archive = SnapArchive(temp.newFolder())
        archive.append("idle=0 outcome=3 copied=-1 firstAudio=800", 40)
        archive.append("idle=0 outcome=1 copied=200 firstAudio=60 audioMs=1240 pillOff=12", 50)
        archive.append("idle=0 outcome=1 copied=900 firstAudio=100 audioMs=30000 checkPosted=904", 51)
        archive.append("idle=1 outcome=2 copied=-1 firstAudio=-1 closed=190", 51)
        val report = archive.report(7, 51)
        assertTrue("3 sessions · 2 copies" in report)
        assertTrue("Press to first audio   80 ms (2)" in report)
        assertTrue("Stop to dismiss request   12 ms (1)" in report)
        assertTrue("Stop to checkmark   904 ms (1)" in report)
        assertTrue("Stop to copy   550 ms (2)" in report)
        assertTrue("Stop to copy, 30s+   900 ms (1)" in report)
        assertTrue("Stop to close, no words   190 ms (1)" in report)
        assertTrue("1 failed" in archive.report(30, 51))
    }

    @Test fun liveReportAccountsForOlderRetryOrderAndSkipsUnsentTurns() {
        val archive = SnapArchive(temp.newFolder())
        fun add(fields: String) = archive.append("provider=2 audioMs=33000 $fields", 5)
        add("liveErr=0 copied=800 liveEnd=100 liveDone=750 allocStart=1 allocated=201")
        add("liveErr=0 copied=600 liveEnd=100 liveDone=550 allocStart=1 allocated=99")
        add("liveErr=1011 copied=1500 groqStart=500 batchStart=600 batchDone=1490")
        add("liveErr=12 copied=2000 batchStart=400 groqStart=800")
        add("liveErr=1011 outcome=4")
        add("liveErr=1011 localSilence=1")
        add("liveErr=1011 outcome=3 batchStart=800 batchDone=-1")
        archive.append("provider=3 copied=500 liveErr=1011", 5)
        val report = archive.report(7, 5)
        assertTrue("Mic opens ≥200 ms   1/2" in report)
        assertTrue("Gemini Live · 5 sessions" in report)
        assertTrue("Error 1011 · 2   Timeouts · 1" in report)
        assertTrue("2 Live · 1 Gemini retry · 1 Groq" in report)
        assertTrue("Live wait p95   650 ms" in report)
        assertTrue("Gemini retry request   890 ms (1)" in report)
        assertTrue("30s+ copy, Live   700 ms (2)" in report)
        assertTrue("30s+ copy, recovered   1750 ms (2)" in report)
    }

    @Test fun reportSeparatesBuildsAndRecoveryPaths() {
        val archive = SnapArchive(temp.newFolder())
        for (i in 1..20) archive.append("provider=2 build=33 audioMs=2000 copied=$i", 1)
        archive.append("provider=2 build=32 audioMs=2000 copied=42 batchStart=3", 1)
        val report = archive.report(7, 1)
        assertTrue("β33 Live <4s direct\n10 / 19 ms (20)" in report)
        assertTrue("β32 Live <4s retry\n42 / 42 ms (1)" in report)
    }

    @Test fun archiveRefusesTextAndSkipsInvalidRows() {
        val dir = temp.newFolder()
        val archive = SnapArchive(dir)
        assertTrue(runCatching { archive.append("copied=1 text=hello", 1) }.isFailure)
        dir.resolve("1").writeText("bad row\n")
        archive.append("mic=-1", 1)
        val rows = mutableListOf<String>()
        archive.forEach(90, 1) { _, row -> rows += row }
        assertEquals(listOf("mic=-1"), rows)
    }

    @Test fun outcomesNeverStoreErrorText() {
        val trace = SnapTrace(1000L, 1L, false, 3, 6, 12, 30)
        trace.ended("sensitive error details")
        assertFalse("sensitive" in trace.row())
        assertTrue("outcome=3 " in trace.row())
        trace.ended(NO_WORDS)
        assertTrue("outcome=2 " in trace.row())
        trace.ended(null, cancelled = true)
        assertTrue("outcome=4 " in trace.row())
        trace.copied = 140
        assertTrue("outcome=1 " in trace.row())
    }

    @Test fun traceRowRemainsStrictlyNumericAndIncludesCascadeDiagnostics() {
        val trace = SnapTrace(1000L, 1L, false, 3, 6, 12, 30)
        trace.allocStart = 42L
        trace.setupDone = 52L
        trace.localSilence = true
        trace.tailMs = 0
        trace.livePartial = 1
        trace.audioMs = 4200L
        trace.provider = SnapTrace.LIVE
        trace.liveDone = 140L
        trace.liveErr = Gemini.ERR_LIVE_FINISH_TIMEOUT
        trace.batchRetry = true
        trace.batchErr = 503
        trace.groqRetry = true
        trace.groqStart = 190L
        trace.groqErr = 429
        trace.fallback = 240L
        trace.offlineMode = SnapTrace.OFFLINE_NPU
        val row = "SnapTiming ${trace.row()}"
        assertTrue(Regex("^SnapTiming (?:[a-zA-Z]+=-?\\d+ *)+$").matches(row))
        assertTrue("allocStart=42" in row)
        assertTrue("setupDone=52" in row)
        assertTrue("tailMs=0" in row)
        assertTrue("localSilence=1" in row)
        assertTrue("livePartial=1" in row)
        assertTrue("liveDone=140" in row)
        assertTrue("liveErr=12" in row)
        assertTrue("batchErr=503" in row)
        assertTrue("groqRetry=1" in row)
        assertTrue("groqStart=190" in row)
        assertTrue("groqErr=429" in row)
        assertTrue("offlineMode=1" in row)
        assertTrue("audioMs=4200" in row)
    }
}
