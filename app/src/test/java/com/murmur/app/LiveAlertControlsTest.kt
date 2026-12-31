package com.murmur.app

import org.junit.Assert.*
import org.junit.Test

class LiveAlertControlsTest {
    private val controls = LiveAlertControls("current")

    @Test fun temporaryAlertsCannotOverwriteTheForegroundNotification() {
        assertNotEquals(DictationService.READY_ID, LiveAlerts.RECORDING)
        assertNotEquals(DictationService.READY_ID, LiveAlerts.PREVIEW)
        assertNotEquals(LiveAlerts.PREVIEW, LiveAlerts.RECORDING)
        assertTrue(LiveAlerts.RECORDING_TIMEOUT_MS > 5 * 60_000L)
    }

    @Test fun stopDismissesTheTimerOnceBeforeMovingCancelIntoTheShade() {
        val events = mutableListOf<String>()
        val display = LiveAlertDisplay(
            { events += "dismiss" },
            { events += if (it) "shade busy" else "shade ready" },
        )
        controls.requestFinish(Phase.Listening)
        display.finish() // Snap Key
        display.finish() // Phase.Finishing observer
        assertEquals(listOf("dismiss", "shade busy"), events)
        assertTrue(controls.copyIfRequested(locked = false) { events += "copy" })
        display.close()
        display.close()
        display.finish() // late Binder callback
        assertEquals(listOf("dismiss", "shade busy", "copy", "shade ready"), events)
    }

    @Test fun cancellationOrFailedPromotionDismissesWithoutShowingProcessing() {
        val events = mutableListOf<String>()
        val display = LiveAlertDisplay({ events += "dismiss" }, { fail("Unexpected status") })
        display.close()
        display.finish()
        display.close()
        assertEquals(listOf("dismiss"), events)
    }

    @Test fun cancellationInTheShadeRestoresReadyAndBlocksLateCopy() {
        val events = mutableListOf<String>()
        val display = LiveAlertDisplay({ events += "dismiss" }, { events += "busy=$it" })
        controls.requestFinish(Phase.Listening)
        display.finish()
        controls.cancel()
        display.close()
        assertFalse(controls.copyIfRequested(locked = false) { fail("Cancelled") })
        assertEquals(listOf("dismiss", "busy=true", "busy=false"), events)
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
