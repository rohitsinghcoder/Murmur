package com.murmur.app

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

class LiveAlertControlsTest {
    private val controls = LiveAlertControls("current")

    @Test fun temporaryAlertsCannotOverwriteTheForegroundNotification() {
        assertNotEquals(DictationService.READY_ID, LiveAlerts.RECORDING)
        assertNotEquals(DictationService.READY_ID, LiveAlerts.PREVIEW)
        assertNotEquals(LiveAlerts.PREVIEW, LiveAlerts.RECORDING)
        assertTrue(LiveAlerts.RECORDING_TIMEOUT_MS > 5 * 60_000L)
    }

    @Test fun successfulCopyUsesTheOriginalShortCheckmark() {
        assertEquals("✔\uFE0E", LiveAlerts.CHECK)
        assertEquals(750L, LiveAlerts.CONFIRMATION_MS)
    }

    @Test fun fastResultSkipsIntermediateNotificationAndNeverWaitsForStatus() = runBlocking {
        val state = MutableStateFlow(DictationState(phase = Phase.Finishing, recordingStartedAt = 12L))
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            awaitLiveResult(state, 12L, 60_000L) { fail("Unexpected timer update") }
        }
        yield()
        state.value = DictationState(phase = Phase.Ready)
        assertEquals(Phase.Ready, withTimeout(2_000L) { result.await() }.phase)
    }

    @Test fun slowerResultUpdatesTheExpandedStatusOnlyOnce() = runBlocking {
        val state = MutableStateFlow(DictationState(phase = Phase.Finishing, recordingStartedAt = 12L))
        var updates = 0
        val result = withTimeout(2_000L) {
            awaitLiveResult(state, 12L, 0L) {
                updates++
                state.value = DictationState(phase = Phase.Ready)
            }
        }
        assertEquals(1, updates)
        assertEquals(Phase.Ready, result.phase)
    }

    @Test fun staleStatusCannotReplaceANewTimer() = runBlocking {
        val next = DictationState(phase = Phase.Listening, recordingStartedAt = 100L)
        val state = MutableStateFlow(next)
        assertSame(next, awaitLiveResult(state, 12L, 0L) { fail("Stale update") })
    }

    @Test fun cancellationRemovesPendingStatusUpdate() = runBlocking {
        val state = MutableStateFlow(DictationState(phase = Phase.Finishing, recordingStartedAt = 12L))
        val result = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitLiveResult(state, 12L) { fail("Cancelled status") }
        }
        yield()
        result.cancelAndJoin()
        assertTrue(result.isCancelled)
    }

    @Test fun onlyCurrentNotificationCanControlRecorder() {
        assertFalse(controls.accepts(null))
        assertFalse(controls.accepts("previous"))
        assertTrue(controls.accepts("current"))
        controls.cancel()
        assertFalse(controls.accepts("current"))
    }

    @Test fun autoStopDoesNotOverwriteClipboard() {
        for (phase in Phase.entries.filterNot { it == Phase.Listening }) {
            assertFalse(controls.requestFinish(phase))
        }
        assertFalse(controls.canCopy(locked = false))
    }

    @Test fun finishIsIdempotentAndRequiresUnlockedPhoneToCopy() {
        assertTrue(controls.requestFinish(Phase.Listening))
        assertFalse(controls.requestFinish(Phase.Listening))
        assertTrue(controls.canCopy(locked = false))
        assertFalse(controls.canCopy(locked = true))
    }

    @Test fun cancelDuringTranscriptionSuppressesLateResult() {
        assertTrue(controls.requestFinish(Phase.Listening))
        controls.cancel()
        assertFalse(controls.canCopy(locked = false))
        assertFalse(controls.requestFinish(Phase.Listening))
    }

    @Test fun confirmationRequiresASuccessfulClipboardWriteAndOnlyHappensOnce() {
        controls.requestFinish(Phase.Listening)
        assertFalse(controls.copied)
        var writes = 0
        assertTrue(controls.copyIfRequested(locked = false) {
            assertFalse(controls.copied)
            writes++
        })
        assertTrue(controls.copied)
        assertFalse(controls.copyIfRequested(locked = false) { writes++ })
        assertEquals(1, writes)
    }

    @Test fun failedClipboardWriteNeverConfirms() {
        controls.requestFinish(Phase.Listening)
        assertThrows(SecurityException::class.java) {
            controls.copyIfRequested(locked = false) { throw SecurityException() }
        }
        assertFalse(controls.copied)
    }

    @Test fun autoStopLockAndCancelNeverWriteOrConfirm() {
        assertFalse(controls.copyIfRequested(locked = false) { fail() })
        controls.requestFinish(Phase.Listening)
        assertFalse(controls.copyIfRequested(locked = true) { fail() })
        controls.cancel()
        assertFalse(controls.copyIfRequested(locked = false) { fail() })
        assertFalse(controls.copied)
    }
}
