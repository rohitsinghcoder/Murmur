package com.murmur.app

import android.app.KeyguardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Positive-only short-TTL cache keyed by `(callerPkg, callerUid)` to skip repeated
 * `PackageManager.checkSignatures` Binder IPCs on every Snap Key press. Reinstalling a package
 * under a different cert assigns a new UID and immediately misses the cache.
 */
internal class CallerVerificationCache(private val ttlMs: Long = 30_000L) {
    @Volatile private var cachedPkg: String? = null
    @Volatile private var cachedUid: Int = -1
    @Volatile private var cachedUntilMs: Long = 0L

    fun isVerified(
        callerPkg: String,
        callerUid: Int,
        nowMs: Long = SystemClock.elapsedRealtime(),
        verify: () -> Boolean,
    ): Boolean {
        if (callerUid >= 0 && callerPkg == cachedPkg && callerUid == cachedUid && nowMs < cachedUntilMs) {
            return true
        }
        val ok = verify()
        if (ok && callerUid >= 0) {
            cachedPkg = callerPkg
            cachedUid = callerUid
            cachedUntilMs = nowMs + ttlMs
        }
        return ok
    }

    fun invalidate() {
        cachedPkg = null
        cachedUid = -1
        cachedUntilMs = 0L
    }
}

/** Rejects duplicate, replayed or bounced snap signals while staying idempotent across IPC retries. */
internal class SnapSignalGate(private val debounceMs: Long = 350L) {
    private var lastSeq = -1L
    private var lastEventMs = -1L

    @Synchronized
    fun accept(seq: Long, eventMs: Long): Boolean {
        if (seq > 0L && seq == lastSeq) return false
        if (eventMs > 0L && lastEventMs > 0L) {
            if (eventMs <= lastEventMs) return false
            if (eventMs - lastEventMs < debounceMs) return false
        }
        if (seq > 0L) lastSeq = seq
        if (eventMs > 0L) lastEventMs = eventMs
        return true
    }
}

/** Milliseconds since the physical press. Handoff is when we release the transparent activity.
 * The phone controls when it actually draws the capsule. */
internal data class AlertStartup(
    val createMs: Long, val readyMs: Long = -1, val postedMs: Long = -1, val handoffMs: Long = -1,
    val micMs: Long = -1,
)

/** Pure numeric latency and event counters for Snap Key diagnostics. Never stores user text. */
internal object SnapMetrics {
    @Volatile private var sessionPressMs = -1L
    @Volatile private var sessionCreateMs = -1L
    @Volatile private var frameMarked = false
    @Volatile private var micMarked = false
    @Volatile private var startup: AlertStartup? = null
    @Volatile private var slowest: AlertStartup? = null

    @Volatile var lastPressToCreateMs = -1L
        private set
    @Volatile var lastPressToFrameMs = -1L
        private set
    @Volatile var lastPressToMicMs = -1L
        private set
    @Volatile var lastCreateToFrameMs = -1L
        private set
    @Volatile var lastCreateToMicMs = -1L
        private set

    private val bridgeSnaps = AtomicInteger(0)
    private val bridgeFinishes = AtomicInteger(0)
    private val bridgeLaunches = AtomicInteger(0)
    private val bridgeDupes = AtomicInteger(0)
    private val newIntents = AtomicInteger(0)

    @Synchronized fun markCreate(pressMs: Long, nowMs: Long) {
        sessionPressMs = pressMs
        sessionCreateMs = nowMs
        frameMarked = false
        micMarked = false
        lastPressToFrameMs = -1L
        lastPressToMicMs = -1L
        lastCreateToFrameMs = -1L
        lastCreateToMicMs = -1L
        lastPressToCreateMs = if (pressMs > 0L) (nowMs - pressMs).coerceIn(0L, 60_000L) else -1L
        startup = if (pressMs > 0L) AlertStartup(lastPressToCreateMs) else null
    }

    @Synchronized fun markReady(nowMs: Long) {
        startup = startup?.copy(readyMs = nowMs - sessionPressMs)
    }

    @Synchronized fun markPosted(nowMs: Long) {
        startup = startup?.copy(postedMs = nowMs - sessionPressMs)
    }

    @Synchronized fun markHandoff(nowMs: Long) {
        val sample = startup?.copy(handoffMs = nowMs - sessionPressMs) ?: return
        startup = sample
        // Don't lose a slow first press when a follow-up press is fast.
        if (sample.handoffMs > (slowest?.handoffMs ?: -1L)) slowest = sample
    }

    @Synchronized fun markFirstFrame(nowMs: Long) {
        if (frameMarked) return
        frameMarked = true
        val create = sessionCreateMs
        val press = sessionPressMs
        if (create > 0L) lastCreateToFrameMs = (nowMs - create).coerceIn(0L, 60_000L)
        if (press > 0L) lastPressToFrameMs = (nowMs - press).coerceIn(0L, 60_000L)
    }

    @Synchronized fun markMicStarted(nowMs: Long) {
        if (micMarked) return
        micMarked = true
        val create = sessionCreateMs
        val press = sessionPressMs
        if (create > 0L) lastCreateToMicMs = (nowMs - create).coerceIn(0L, 60_000L)
        if (press > 0L) lastPressToMicMs = (nowMs - press).coerceIn(0L, 60_000L)
        val sample = startup ?: return
        startup = sample.copy(micMs = lastPressToMicMs)
        if (slowest === sample) slowest = startup
    }

    fun markBridgeResult(status: String) {
        bridgeSnaps.incrementAndGet()
        when (status) {
            "finishing", "copied" -> bridgeFinishes.incrementAndGet()
            "launch" -> bridgeLaunches.incrementAndGet()
            "duplicate" -> bridgeDupes.incrementAndGet()
        }
    }

    fun markNewIntent() {
        newIntents.incrementAndGet()
    }

    fun summary(): String =
        "SnapMetrics pressToCreateMs=$lastPressToCreateMs pressToFrameMs=$lastPressToFrameMs " +
            "pressToMicMs=$lastPressToMicMs createToFrameMs=$lastCreateToFrameMs " +
            "createToMicMs=$lastCreateToMicMs snaps=${bridgeSnaps.get()} " +
            "finishes=${bridgeFinishes.get()} launches=${bridgeLaunches.get()} " +
            "dupes=${bridgeDupes.get()} newIntents=${newIntents.get()} latest=$startup slowest=$slowest"

    fun toBundle(): Bundle = Bundle().apply {
        putString("summary", summary())
        putLong("pressToCreateMs", lastPressToCreateMs)
        putLong("pressToFrameMs", lastPressToFrameMs)
        putLong("pressToMicMs", lastPressToMicMs)
        putLong("createToFrameMs", lastCreateToFrameMs)
        putLong("createToMicMs", lastCreateToMicMs)
        putInt("snaps", bridgeSnaps.get())
        putInt("finishes", bridgeFinishes.get())
        putInt("launches", bridgeLaunches.get())
        putInt("dupes", bridgeDupes.get())
        putInt("newIntents", newIntents.get())
    }
}

/**
 * Signature-protected IPC endpoint for the paired Murmur Key companion.
 * Finishes an active Quick Dictate session in-process without background startActivity,
 * and can warm non-mic caches on demand. Never starts the microphone directly.
 */
class SnapBridge : ContentProvider() {
    companion object {
        const val METHOD_SNAP = "snap"
        const val METHOD_WARMUP = "warmup"
        const val METHOD_STATS = "stats"
        const val EXTRA_SEQ = "seq"
        const val EXTRA_EVENT_MS = "event_ms"
        const val EXTRA_STATUS = "status"

        private const val SNAP_COMPANION = "com.murmur.snap"
        private val main by lazy { Handler(Looper.getMainLooper()) }
        private val gate = SnapSignalGate()
        private val callerCache = CallerVerificationCache()

        /**
         * Avoid racing an HTTP/1.1 HEAD warmup against an imminent Gemini Live WebSocket upgrade
         * on `handleSnap("launch")` (`keyOnly = true`), since both compete for the single pooled
         * HTTP/1.1 socket. Still pre-warm on unlock/idle warmup (`keyOnly = false`) and batch Gemini.
         */
        internal fun shouldWarmGeminiNetworkOnSnap(active: Provider, keyOnly: Boolean): Boolean =
            active.google && !(keyOnly && active == Provider.Live)

        internal fun warmAsync(ctx: Context, keyOnly: Boolean = false) {
            val appCtx = ctx.applicationContext
            AppExecutors.fastWarmPool.execute {
                runCatching {
                    Prefs.warmCache(appCtx)
                    LiveAlerts.warmBadge(appCtx)
                    val active = Prefs.provider(appCtx)
                    val cloud = Prefs.useCloud(appCtx)
                    if (active.google) {
                        Gemini.warmUp()
                        if (cloud && shouldWarmGeminiNetworkOnSnap(active, keyOnly)) {
                            AppExecutors.netPool.execute {
                                Gemini.warmUpNetwork(forLiveWebSocket = active == Provider.Live)
                            }
                        }
                    }
                    if (cloud && (active == Provider.Groq || (!keyOnly && Prefs.hasApiKey(appCtx, Provider.Groq)))) {
                        AppExecutors.netPool.execute { GroqClient.warmUp() }
                    }
                }
            }
            if (!keyOnly) {
                AppExecutors.bgDiskPool.execute {
                    runCatching {
                        History.load(appCtx)
                        PersonalMemory.load(appCtx)
                    }
                }
            }
        }
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return statusBundle("unavailable")
        if (!callerSignedSame(ctx)) return statusBundle("denied")
        return when (method) {
            METHOD_WARMUP -> {
                warmAsync(ctx)
                statusBundle("warm")
            }
            METHOD_STATS -> SnapMetrics.toBundle()
            METHOD_SNAP -> handleSnap(ctx, extras)
            else -> statusBundle("unknown")
        }
    }

    private fun callerSignedSame(ctx: Context): Boolean {
        val caller = callingPackage ?: return false
        if (caller == ctx.packageName) return true
        if (caller != SNAP_COMPANION) return false
        val uid = Binder.getCallingUid()
        return callerCache.isVerified(caller, uid) {
            @Suppress("DEPRECATION")
            ctx.packageManager.checkSignatures(ctx.packageName, caller) == PackageManager.SIGNATURE_MATCH
        }
    }

    private fun handleSnap(ctx: Context, extras: Bundle?): Bundle {
        val km = ctx.getSystemService(KeyguardManager::class.java)
        if (km?.isKeyguardLocked == true) return statusBundle("locked")
        val seq = extras?.getLong(EXTRA_SEQ, -1L) ?: -1L
        val eventMs = extras?.getLong(EXTRA_EVENT_MS, -1L) ?: -1L
        if (!gate.accept(seq, eventMs)) {
            SnapMetrics.markBridgeResult("duplicate")
            return statusBundle("duplicate")
        }
        val activeSnapshot = QuickDictateActivity.activeInstance
        val liveSnapshot = DictationService.instance?.liveSession
        val fastStatus = if (activeSnapshot == null && liveSnapshot?.detached == true) {
            // Fast path: detached System Live Alert finishes directly on the Binder thread
            // with atomic session-token binding so a closed alert can never stop a new session.
            liveSnapshot.finishFromBridge(eventMs)
        } else null
        val status = when {
            fastStatus != null -> if (fastStatus == "stale") "duplicate" else fastStatus
            activeSnapshot == null && liveSnapshot == null -> "launch"
            else -> runOnMainSync {
                val active = QuickDictateActivity.activeInstance
                val live = DictationService.instance?.liveSession
                if (active != null && active !== activeSnapshot) {
                    "duplicate"
                } else if (active != null && !active.isFinishing && !active.isDestroyed) {
                    active.handleSnapSignal(eventMs, seq)
                } else if (live != null && liveSnapshot != null && live !== liveSnapshot) {
                    "duplicate"
                } else if (live?.detached == true) {
                    live.finishFromBridge(eventMs).let { if (it == "stale") "duplicate" else it }
                } else "launch"
            }
        }
        if (status == "launch") warmAsync(ctx, keyOnly = true)
        SnapMetrics.markBridgeResult(status)
        return statusBundle(status)
    }

    private fun runOnMainSync(block: () -> String): String {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val ref = AtomicReference("timeout")
        val latch = CountDownLatch(1)
        main.post {
            try {
                ref.set(block())
            } finally {
                latch.countDown()
            }
        }
        latch.await(450, TimeUnit.MILLISECONDS)
        return ref.get()
    }

    private fun statusBundle(status: String) = Bundle().apply {
        putString(EXTRA_STATUS, status)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
