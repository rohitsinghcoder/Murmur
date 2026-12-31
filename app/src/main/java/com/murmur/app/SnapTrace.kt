package com.murmur.app

import android.content.Context
import android.content.Intent
import android.os.SystemClock

internal const val NO_WORDS = "Didn't catch any words"

/** Durations only. No wall times, IDs, audio, transcript, app names or raw key events. */
internal class SnapTrace(
    private val press: Long,
    private val idle: Long,
    private val cold: Boolean,
    private val detect: Long,
    private val checked: Long,
    private val launch: Long,
    private val create: Long,
) {
    @Volatile var ready = -1L
    @Volatile var posted = -1L
    @Volatile var handoff = -1L
    @Volatile var worker = -1L
    @Volatile var allocStart = -1L
    @Volatile var setupDone = -1L
    @Volatile var allocated = -1L
    @Volatile var startCall = -1L
    @Volatile var mic = -1L
    @Volatile var firstAudio = -1L
    @Volatile private var stop = -1L
    @Volatile private var stopDispatch = -1L
    @Volatile var tailMs = -1L
    @Volatile var localSilence = false
    @Volatile var lastBuffer = -1L
    @Volatile var released = -1L
    @Volatile var audioMs = -1L
    @Volatile var provider = 0
    @Volatile var noise = 0
    @Volatile var liveInterim = -1
    @Volatile var livePartial = -1
    @Volatile var checkPosted = -1L
    @Volatile var pillOff = -1L
    @Volatile var processing = -1L
    @Volatile var closed = -1L
    @Volatile var outcome = 0

    fun ended(error: String?, cancelled: Boolean = false) {
        outcome = when {
            cancelled -> CANCELLED
            error == NO_WORDS -> NO_SPEECH
            error != null -> FAILED
            delivering >= 0 || audioMs >= 0 -> DELIVERED
            else -> 0
        }
    }

    @Volatile var liveEnd = -1L
    @Volatile var liveDone = -1L
    @Volatile var liveErr = 0
    @Volatile var batchRetry = false
    @Volatile var batchStart = -1L
    @Volatile var liveDroppedAt = -1L
    @Volatile var network = 0
    @Volatile var batchDone = -1L
    @Volatile var encodeStart = -1L
    @Volatile var encodeDone = -1L
    @Volatile var encodeCpu = -1L
    @Volatile var speculative = false
    @Volatile var batchErr = 0
    @Volatile var groqRetry = false
    @Volatile var groqStart = -1L
    @Volatile var groqErr = 0
    @Volatile var fallback = -1L
    @Volatile var offlineMode = 0
    @Volatile var prepared = -1L
    @Volatile var recognized = -1L
    @Volatile var delivering = -1L
    @Volatile var copied = -1L

    private val persistLock = Any()
    private var expectingRelease = false
    private var releaseDone = false
    private var persisted = false
    private var pendingPersist: (() -> Unit)? = null

    fun expectRelease() {
        synchronized(persistLock) {
            expectingRelease = true
        }
    }

    fun markReleased() {
        val action = synchronized(persistLock) {
            releaseDone = true
            val pending = pendingPersist
            if (pending != null && !persisted) {
                persisted = true
                pendingPersist = null
                pending
            } else null
        }
        action?.invoke()
    }

    fun elapsed(now: Long = SystemClock.uptimeMillis()) = (now - press).coerceIn(0L, 60000L)
    @Synchronized
    fun finish(event: Long, received: Long) {
        if (stop >= 0) return
        val physical = event in press..received
        stop = if (physical) event else received
        if (physical) stopDispatch = received - event
    }
    fun sinceStop(now: Long = SystemClock.uptimeMillis()): Long {
        val origin = stop
        return if (origin < 0) -1 else (now - origin).coerceIn(0L, 600000L)
    }

    fun row() = "idle=$idle cold=${if (cold) 1 else 0} detect=$detect checked=$checked launch=$launch " +
        "create=$create ready=$ready worker=$worker allocStart=$allocStart allocated=$allocated startCall=$startCall mic=$mic " +
        "setupDone=$setupDone tailMs=$tailMs localSilence=${if (localSilence) 1 else 0} " +
        "firstAudio=$firstAudio posted=$posted handoff=$handoff stopDispatch=$stopDispatch " +
        "lastBuffer=$lastBuffer released=$released copied=$copied build=33 provider=$provider fallback=$fallback " +
        "livePartial=$livePartial liveEnd=$liveEnd liveDone=$liveDone liveErr=$liveErr batchRetry=${if (batchRetry) 1 else 0} " +
        "network=$network liveDroppedAt=$liveDroppedAt batchDone=$batchDone speculative=${if (speculative) 1 else 0} " +
        "encodeStart=$encodeStart encodeDone=$encodeDone encodeCpu=$encodeCpu " +
        "batchStart=$batchStart batchErr=$batchErr groqRetry=${if (groqRetry) 1 else 0} groqStart=$groqStart groqErr=$groqErr " +
        "offlineMode=$offlineMode audioMs=$audioMs noise=$noise liveInterim=$liveInterim " +
        "checkPosted=$checkPosted pillOff=$pillOff processing=$processing closed=$closed outcome=${if (copied >= 0) COPIED else outcome} " +
        "prepared=$prepared recognized=$recognized delivering=$delivering"

    /**
     * Persists this trace sample once without blocking the UI thread. When HAL audio release is
     * still overlapping transcription ([expectRelease] called and [markReleased] not yet reached),
     * defers snapshotting [row] until [markReleased] so `released` is recorded accurately.
     */
    fun persist(app: Context) {
        closed = sinceStop()
        val appCtx = app.applicationContext ?: app
        persistWith { sample ->
            DictationService.diskPool.execute { runCatching { SnapArchive.open(appCtx).append(sample) } }
        }
    }

    internal fun persistWith(sink: (String) -> Unit) {
        val runNow = synchronized(persistLock) {
            if (persisted) return
            if (expectingRelease && !releaseDone) {
                pendingPersist = { sink(row()) }
                false
            } else {
                persisted = true
                true
            }
        }
        if (runNow) sink(row())
    }

    companion object {
        const val GEMINI = 1
        const val LIVE = 2
        const val GROQ = 3
        const val OFFLINE = 4
        const val OFFLINE_NPU = 1
        const val OFFLINE_CPU = 2
        const val COPIED = 1
        const val NO_SPEECH = 2
        const val FAILED = 3
        const val CANCELLED = 4
        const val DELIVERED = 5
        fun from(intent: Intent, press: Long, created: Long, cold: Boolean): SnapTrace? {
            if (press <= 0 || created - press !in 0L..60000L) return null
            fun timing(name: String) = intent.getLongExtra(name, -1L).coerceIn(-1L, 60000L)
            return SnapTrace(press, timing("idle").coerceAtMost(1L), cold, timing("detect_ms"),
                timing("checked_ms"), timing("launch_ms"), created - press)
        }
    }
}

/** Don't cut through a trailing syllable. A quiet ending already has its audio padding. */
internal object StopTail {
    const val FULL_MS = 220L

    // Read only the remaining tail on the final blocking read, not another full 20 ms.
    fun samplesToRead(capacity: Int, deadline: Long, now: Long): Int {
        if (deadline == Long.MAX_VALUE) return capacity
        val ms = (deadline - now).coerceAtLeast(0)
        return minOf(capacity.toLong(), ms * SAMPLE_RATE / 1000).toInt()
    }
    fun duration(quick: Boolean, quietMs: Long, explicit: Boolean = quick): Long =
        when {
            !explicit -> FULL_MS
            // On keyboard and Home retain the entire margin during a word. Credit
            // only a sustained pause, leaving at least 220 ms of trailing silence.
            !quick -> if (quietMs < 100L) FULL_MS else (FULL_MS - quietMs).coerceAtLeast(0L)
            // Credit quiet audio already captured in 20 ms reads. Keep at least 160 ms
            // around uncertain endings, with the original 120 ms cap for active speech.
            else -> (160L - quietMs).coerceIn(0L, 120L)
        }
}
