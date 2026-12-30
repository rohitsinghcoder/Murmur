package com.murmur.app

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.edit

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
    @Volatile var livePartial = -1
    @Volatile var liveEnd = -1L
    @Volatile var liveDone = -1L
    @Volatile var liveErr = 0
    @Volatile var batchRetry = false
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
        "lastBuffer=$lastBuffer released=$released copied=$copied build=28 provider=$provider fallback=$fallback " +
        "livePartial=$livePartial liveEnd=$liveEnd liveDone=$liveDone liveErr=$liveErr batchRetry=${if (batchRetry) 1 else 0} " +
        "batchErr=$batchErr groqRetry=${if (groqRetry) 1 else 0} groqStart=$groqStart groqErr=$groqErr " +
        "offlineMode=$offlineMode audioMs=$audioMs " +
        "prepared=$prepared recognized=$recognized delivering=$delivering"

    /**
     * Persists this trace sample once without blocking the UI thread. When HAL audio release is
     * still overlapping transcription ([expectRelease] called and [markReleased] not yet reached),
     * defers snapshotting [row] until [markReleased] so `released` is recorded accurately.
     */
    fun persist(app: Context) {
        val appCtx = app.applicationContext ?: app
        persistWith { sample ->
            AppExecutors.bgDiskPool.execute { runCatching { save(appCtx, sample) } }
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
        const val MAX_SAMPLES = 48
        private const val FILE = "snap_timings"
        private const val KEY = "beta18"
        fun from(intent: Intent, press: Long, created: Long, cold: Boolean): SnapTrace? {
            if (press <= 0 || created - press !in 0L..60000L) return null
            fun timing(name: String) = intent.getLongExtra(name, -1L).coerceIn(-1L, 60000L)
            return SnapTrace(press, timing("idle").coerceAtMost(1L), cold, timing("detect_ms"),
                timing("checked_ms"), timing("launch_ms"), created - press)
        }

        // Preserve separate peaks, even when a quick second press follows a slow first one.
        fun retain(rows: List<String>): List<String> {
            if (rows.size <= MAX_SAMPLES) return rows
            val peaks = listOf("mic", "handoff", "copied").map { field ->
                rows.indices.maxBy { i -> rows[i].substringAfter("$field=", "-1").substringBefore(' ').toLongOrNull() ?: -1L }
            }.distinct()
            val recent = rows.indices.reversed().asSequence().filter { it !in peaks }.take(MAX_SAMPLES - peaks.size)
            return (peaks + recent).sorted().map { rows[it] }
        }

        fun read(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY, null)?.lines().orEmpty().filter { it.isNotBlank() }

        @Synchronized fun save(ctx: Context, row: String) {
            val history = retain(read(ctx) + row)
            ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit { putString(KEY, history.joinToString("\n")) }
        }
    }
}

/** Don't cut through a trailing syllable. A quiet ending already has its audio padding. */
internal object StopTail {
    const val FULL_MS = 220L

    // Read only the remaining tail on the final blocking read, not another full 50 ms.
    fun samplesToRead(capacity: Int, deadline: Long, now: Long): Int {
        if (deadline == Long.MAX_VALUE) return capacity
        val ms = (deadline - now).coerceAtLeast(0)
        return minOf(capacity.toLong(), ms * SAMPLE_RATE / 1000).toInt()
    }

    /** Shortens stop tail on quiet endings for all explicit user stops; preserves [FULL_MS] for non-explicit stops. */
    fun duration(explicit: Boolean, quietMs: Long): Long =
        when {
            !explicit -> FULL_MS
            // Seven quiet 50 ms blocks already cover the end of the last syllable.
            quietMs >= 350 -> 0L
            quietMs >= 150 -> 50L
            else -> 120L
        }
}
