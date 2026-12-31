package com.murmur.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File
import java.io.FileDescriptor
import java.io.PrintWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

internal enum class CascadeTier {
    Live,
    GeminiBatch,
    Groq,
    Offline,
}

internal data class CascadeOutcome(
    val tier: CascadeTier? = null,
    val raw: String = "",
    val finalText: String = "",
    val source: String = "",
    val primaryFailure: Throwable? = null,
    val cancelled: Boolean = false,
)

internal fun classifyGeminiError(error: Throwable?): Int = when (error) {
    null -> Gemini.ERR_BATCH_EMPTY
    is Gemini.Failure -> error.status
    is IllegalStateException -> Gemini.ERR_BATCH_INCOMPLETE
    else -> Gemini.ERR_BATCH_IO
}

internal fun classifyGroqError(error: Throwable?): Int = when (error) {
    null -> Gemini.ERR_BATCH_EMPTY
    is GroqClient.HttpException -> error.code
    else -> Gemini.ERR_BATCH_IO
}

/** A failed Live socket says nothing about the separate Gemini batch endpoint.
 * Always try that endpoint before sending audio to a configured secondary provider. */
internal object TranscriptionCascade {
    fun run(
        hasLive: Boolean,
        hasGroq: Boolean,
        canOffline: () -> Boolean,
        isCancelled: () -> Boolean,
        tryLive: () -> Pair<String, String>,
        tryGeminiBatch: () -> Pair<String, String>,
        tryGroq: () -> Triple<String, String, String>,
        tryOffline: () -> Pair<String, String>,
        liveFailureCode: () -> Int = { 0 },
        ambientEmptyTurn: () -> Boolean = { false },
        onLiveDone: (ok: Boolean) -> Unit = {},
        onBatchFailure: (Throwable?) -> Unit = {},
        onGroqFailure: (Throwable?) -> Unit = {},
        onOfflineFinally: () -> Unit = {},
    ): CascadeOutcome {
        if (hasLive) {
            if (isCancelled()) return CascadeOutcome(cancelled = true)
            val (liveRaw, liveFinal) = tryLive()
            if (isCancelled()) return CascadeOutcome(cancelled = true)
            if (liveFinal.isNotBlank()) {
                onLiveDone(true)
                return CascadeOutcome(CascadeTier.Live, liveRaw, liveFinal, "Gemini Live")
            }
            onLiveDone(false)
            val code = liveFailureCode()
            if (code == Gemini.ERR_LIVE_NO_SPEECH || code == Gemini.ERR_LIVE_AMBIENT_TIMEOUT ||
                (code == Gemini.ERR_LIVE_EMPTY_RESULT && ambientEmptyTurn())) return CascadeOutcome()
        }

        var batchFailure: Throwable? = null

        fun runBatch(): CascadeOutcome? {
            if (isCancelled()) return CascadeOutcome(cancelled = true)
            try {
                val (raw, cleaned) = tryGeminiBatch()
                if (isCancelled()) return CascadeOutcome(cancelled = true)
                if (cleaned.isNotBlank()) {
                    return CascadeOutcome(CascadeTier.GeminiBatch, raw, cleaned, "Gemini")
                }
                onBatchFailure(null)
                // Batch Gemini succeeded (HTTP 200, finishReason=STOP) and confirmed no words;
                // do not waste time cascading silence/noise into Groq or cold-loading Offline.
                return CascadeOutcome()
            } catch (e: Throwable) {
                if (isCancelled()) return CascadeOutcome(cancelled = true)
                batchFailure = e
                onBatchFailure(e)
                return null
            }
        }

        fun runGroq(): CascadeOutcome? {
            if (!hasGroq) return null
            if (isCancelled()) return CascadeOutcome(cancelled = true)
            try {
                val (raw, cleaned, src) = tryGroq()
                if (isCancelled()) return CascadeOutcome(cancelled = true)
                if (cleaned.isNotBlank()) {
                    return CascadeOutcome(CascadeTier.Groq, raw, cleaned, src)
                }
                onGroqFailure(null)
            } catch (_: GroqClient.CancelledException) {
                return CascadeOutcome(cancelled = true)
            } catch (e: Throwable) {
                if (isCancelled()) return CascadeOutcome(cancelled = true)
                onGroqFailure(e)
            }
            return null
        }

        runBatch()?.let { return it }
        runGroq()?.let { return it }

        if (isCancelled()) return CascadeOutcome(cancelled = true)
        if (canOffline()) {
            if (isCancelled()) return CascadeOutcome(cancelled = true)
            try {
                val (raw, cleaned) = tryOffline()
                if (isCancelled()) return CascadeOutcome(cancelled = true)
                if (cleaned.isNotBlank()) {
                    return CascadeOutcome(CascadeTier.Offline, raw, cleaned, "Offline")
                }
            } catch (_: Throwable) {
                // Surface the primary cloud error below.
            } finally {
                onOfflineFinally()
            }
        }

        return CascadeOutcome(primaryFailure = batchFailure)
    }
}

internal enum class SessionRoute {
    Gemini,
    Groq,
    OfflineTranscribe,
    OfflineCaptureForRetry,
    RejectOfflineVoiceEdit,
}

internal fun isUsableNetwork(hasInternet: Boolean, isCaptivePortal: Boolean): Boolean =
    hasInternet && !isCaptivePortal

@Suppress("DEPRECATION")
internal fun shouldUnloadOnTrimMemory(level: Int): Boolean =
    level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN &&
        level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW

internal fun chooseSessionRoute(
    useCloud: Boolean,
    networkAvailable: Boolean,
    isGoogle: Boolean,
    isVoiceEdit: Boolean,
    modelInstalled: () -> Boolean,
): SessionRoute {
    val cloudOnline = useCloud && networkAvailable
    return when {
        isVoiceEdit && !cloudOnline -> SessionRoute.RejectOfflineVoiceEdit
        cloudOnline && isGoogle -> SessionRoute.Gemini
        cloudOnline -> SessionRoute.Groq
        modelInstalled() -> SessionRoute.OfflineTranscribe
        else -> SessionRoute.OfflineCaptureForRetry
    }
}

/** App-private retry cache for a single failed clip. Never stores transcripts or editor text. */
internal object FailedClipStore {
    fun wavFile(cacheDir: File) = File(cacheDir, "last_failed.wav")
    fun metaFile(cacheDir: File) = File(cacheDir, "last_failed.json")

    fun pendingAudioMs(cacheDir: File): Long? {
        val wav = wavFile(cacheDir)
        val meta = metaFile(cacheDir)
        if (!wav.isFile || !meta.isFile) return null
        return runCatching {
            JSONObject(meta.readText()).optLong("audioMs", 0L).takeIf { it > 0L }
        }.getOrNull()
    }

    fun save(cacheDir: File, samples: FloatArray, audioMs: Long, appPackage: String?): Boolean {
        if (samples.isEmpty() || audioMs < 500L) return false
        return savePrepared(cacheDir, AudioEncoder.trimAndNormalize(samples), audioMs, appPackage)
    }

    fun savePrepared(
        cacheDir: File,
        prepared: AudioEncoder.PreparedAudio,
        audioMs: Long,
        appPackage: String?,
    ): Boolean {
        if (audioMs < 500L || prepared.samples.size < SAMPLE_RATE / 2) return false
        return runCatching {
            cacheDir.mkdirs()
            wavFile(cacheDir).writeBytes(AudioEncoder.encodeWav(prepared.samples))
            val meta = JSONObject()
                .put("audioMs", audioMs)
                .put("appPkg", appPackage ?: "")
                .toString()
            metaFile(cacheDir).writeText(meta)
            true
        }.getOrDefault(false)
    }

    fun clear(cacheDir: File) {
        runCatching { wavFile(cacheDir).delete() }
        runCatching { metaFile(cacheDir).delete() }
    }

    /** Removes any orphaned temp M4A files left behind by a prior SIGKILL mid-encode. */
    fun sweepOrphanedTempFiles(cacheDir: File) {
        runCatching {
            val cutoff = System.currentTimeMillis() - 5 * 60_000L
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("murmur-aac-") && f.name.endsWith(".m4a") && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        }
    }

    fun wavBytesToFloats(bytes: ByteArray): FloatArray {
        if (bytes.size <= 44) return FloatArray(0)
        val count = (bytes.size - 44) / 2
        val out = FloatArray(count)
        var src = 44
        val scale = 1f / 32768f
        for (i in 0 until count) {
            val lo = bytes[src].toInt() and 0xFF
            val hi = bytes[src + 1].toInt()
            out[i] = ((hi shl 8) or lo) * scale
            src += 2
        }
        return out
    }
}

/** Shares the recording and transcription lifecycle between the activity and voice keyboard. */
class DictationService : Service() {

    companion object {
        private const val ACTION_STOP = "com.murmur.app.STOP"
        private const val CHANNEL = "murmur"
        internal const val READY_ID = 1

        private val inputBufferBytes by lazy {
            // 500 ms (32 KB) HAL ring buffer gives plenty of scheduling headroom without
            // the 128 KB allocation overhead on AudioRecord startup.
            max(AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
            ), SAMPLE_RATE * 4 / 2)
        }
        private const val AUTO_STOP_MS = 30_000L
        private const val MAX_AUDIO_SAMPLES = SAMPLE_RATE * 60 * 5

        private const val CHUNK_MIN_SAMPLES = SAMPLE_RATE * 10
        private const val CHUNK_MAX_SAMPLES = SAMPLE_RATE * 22
        private const val CHUNK_HARD_MAX_SAMPLES = SAMPLE_RATE * 26
        private const val CHUNK_PAUSE_MS = 500L
        private const val CHUNK_DIP_MS = 220L
        private const val SILENCE_RMS = 0.008f
        private const val MIC_READ_SAMPLES = SAMPLE_RATE / 50 // 20 ms = 320 samples

        private val END = FloatArray(0)
        // Distinct identity: the Live or Offline worker can finalize while AudioRecord releases.
        private val LIVE_INPUT_ENDED = FloatArray(0)

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND)
                r.run()
            }, "murmur-worker")
        }

        // The worker and mic executor outlive individual service instances.
        private var prevReleaseDone: CountDownLatch? = null
        private val micExecutor = Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                r.run()
            }, "murmur-mic").apply { isDaemon = true }
        }

        private val netPool = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "murmur-net").apply { isDaemon = true }
        }

        // A history load or archive write must never delay tactile feedback.
        private val hapticPool = Executors.newSingleThreadExecutor { r ->
            Thread(r, "murmur-haptics").apply { isDaemon = true }
        }

        internal val diskPool = Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                r.run()
            }, "murmur-disk").apply { isDaemon = true }
        }

        private val audioFocusRequest by lazy {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
        }

        @Volatile
        var instance: DictationService? = null
            private set

        fun start(ctx: Context) =
            ctx.startForegroundService(Intent(ctx, DictationService::class.java))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, DictationService::class.java).setAction(ACTION_STOP))

        private fun failedWav(ctx: Context) = FailedClipStore.wavFile(ctx.cacheDir)
        private fun failedMeta(ctx: Context) = FailedClipStore.metaFile(ctx.cacheDir)

        /** Restores pending-retry indicator on app start if a failed recording is cached. */
        fun refreshPendingRetry(ctx: Context) {
            val ms = FailedClipStore.pendingAudioMs(ctx.cacheDir)
            Murmur.update { it.copy(pendingRetryAudioMs = ms) }
        }

        fun dismissPendingRetry(ctx: Context) {
            FailedClipStore.clear(ctx.cacheDir)
            Murmur.update { it.copy(pendingRetryAudioMs = null) }
        }

        /** Retries the saved failed recording via Cloud (or Offline fallback) and returns the text. */
        fun retryPending(ctx: Context, onResult: (Result<String>) -> Unit) {
            val appCtx = ctx.applicationContext
            val main = Handler(Looper.getMainLooper())
            netPool.execute {
                val res = runCatching {
                    val wavFile = failedWav(appCtx)
                    if (!wavFile.exists()) error("No failed recording found")
                    val meta = runCatching { JSONObject(failedMeta(appCtx).readText()) }.getOrNull()
                    val appPkg = meta?.optString("appPkg")?.ifBlank { null }
                    val audioMs = meta?.optLong("audioMs", 0L) ?: 0L
                    val wavBytes = wavFile.readBytes()

                    PersonalMemory.load(appCtx)
                    val language = Prefs.language(appCtx)
                    val style = Prefs.cleanupStyle(appCtx)
                    val provider = Prefs.provider(appCtx)
                    val key = Prefs.apiKey(appCtx, provider)
                    var finalText = ""
                    var source = "Cloud"

                    val groqKey = Prefs.groqApiKey(appCtx)
                    val unloadOffline = Prefs.useCloud(appCtx)
                    var lastErr: Throwable? = null
                    var decodedSamples: FloatArray? = null
                    fun getSamples(): FloatArray = decodedSamples ?: wavBytesToFloats(wavBytes).also { decodedSamples = it }
                    var compressedUpload: EncodedAudio? = null
                    fun getUpload(): EncodedAudio {
                        compressedUpload?.let { return it }
                        val encoded = if (audioMs > 4_000L) {
                            AudioEncoder.encodeForUpload(appCtx, AudioEncoder.PreparedAudio(getSamples(), 0.2f))
                        } else {
                            EncodedAudio(wavBytes, "retry.wav", "audio/wav", audioMs, 0.2f)
                        }
                        compressedUpload = encoded
                        return encoded
                    }

                    if (provider.google && key.isNotBlank()) {
                        runCatching {
                            val upload = getUpload()
                            val options = Gemini.options(language, style != CleanupStyle.Exact,
                                PersonalMemory.geminiVocabulary(appCtx))
                            val raw = Gemini.Session(key, options).transcribe(upload.bytes, upload.mimeType, upload.durationMs)
                            if (raw.isNotBlank()) {
                                finalText = PersonalMemory.applyDeterministic(appCtx, raw)
                                source = "Gemini"
                            }
                        }.onFailure { lastErr = it }
                    }
                    if (finalText.isBlank() && groqKey.isNotBlank() && (provider == Provider.Groq || provider.google)) {
                        runCatching {
                            val audio = getUpload()
                            val stt = GroqClient.transcribeAudio(
                                audio = audio,
                                apiKey = groqKey,
                                language = language,
                                prompt = PersonalMemory.whisperPrompt(appCtx),
                                preferFast = (language == Language.English) || Prefs.cloudModel(appCtx) == CloudModel.Fast,
                            )
                            val raw = stt.text.trim()
                            if (raw.isNotBlank()) {
                                val appLabel = History.resolveAppLabel(appCtx, appPkg)
                                val memoryCtx = PersonalMemory.llmContext(appCtx)
                                val autoTone = Prefs.autoAdaptTone(appCtx)
                                val skipLlm = CleanupGate.shouldSkipLlmCleanup(
                                    rawWhisperText = raw,
                                    style = style,
                                    language = language,
                                    beforeCursor = null,
                                    hasSelectedText = false,
                                )
                                finalText = if (style != CleanupStyle.Exact && !skipLlm) {
                                    runCatching {
                                        GroqClient.cleanTranscript(
                                            raw = raw,
                                            apiKey = groqKey,
                                            style = style,
                                            language = language,
                                            appName = appLabel,
                                            beforeCursor = null,
                                            memoryContext = memoryCtx,
                                            autoAdaptTone = autoTone,
                                        ).text
                                    }.getOrElse { Cleanup.tidy(raw, english = language != Language.Hindi) }
                                } else {
                                    Cleanup.tidy(raw, english = language != Language.Hindi)
                                }
                                finalText = PersonalMemory.applyDeterministic(appCtx, finalText)
                                source = if (provider.google) "Groq" else "Cloud"
                            }
                        }.onFailure { if (lastErr == null) lastErr = it }
                    }
                    if (finalText.isBlank() && Engine.isModelInstalled(appCtx)) {
                        val samples = getSamples()
                        var t: Transcriber? = null
                        val raw = try {
                            t = Engine.transcriber(appCtx, transientFallback = unloadOffline)
                            val english = t.backend != Backend.Npu || language == Language.English
                            t.transcribeBatch(samples) to english
                        } finally {
                            try { t?.release() } finally { if (unloadOffline) Engine.unload() }
                        }
                        finalText = PersonalMemory.applyDeterministic(appCtx, Cleanup.tidy(raw.first, raw.second))
                        source = "Offline"
                    } else if (finalText.isBlank() && lastErr != null) {
                        throw lastErr!!
                    } else if (finalText.isBlank() && !provider.google && provider != Provider.Groq) {
                        error("Connect to the internet or install an offline model first")
                    }

                    if (finalText.isBlank()) error("No speech found in saved recording")
                    dismissPendingRetry(appCtx)
                    History.add(appCtx, finalText, audioMs, appPkg, source)
                    finalText
                }
                main.post { onResult(res) }
            }
        }

        private fun wavBytesToFloats(bytes: ByteArray): FloatArray = FailedClipStore.wavBytesToFloats(bytes)

        internal fun notifyTile(ctx: Context) {
            val appCtx = ctx.applicationContext
            diskPool.execute {
                runCatching {
                    TileService.requestListeningState(
                        appCtx,
                        ComponentName(appCtx, MurmurTileService::class.java),
                    )
                }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val clearConfirmation = Runnable { dismissLiveAlert() }
    private val nextSessionId = AtomicLong(0L)
    @Volatile internal var liveSession: QuickLiveSession? = null

    private class Session(val id: Long, val quick: Boolean, val trace: SnapTrace?) {
        @Volatile var finishAt = -1L
        @Volatile var recording = true
        @Volatile var cancelled = false
        @Volatile var micError: String? = null
        @Volatile var google: Gemini.Session? = null
        @Volatile var trailingQuietMs: Long = 0L
        val releaseDone = CountDownLatch(1)
        val cancelHandle = GroqClient.CancelHandle()
    }

    @Volatile private var session: Session? = null
    @Volatile private var destroyed = false
    @Volatile private var loading = false

    private val idle get() = if (destroyed) Phase.Off else Phase.Ready

    private fun report(change: (DictationState) -> DictationState) {
        val current = instance
        if (current == null || current === this) Murmur.update(change)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (main.hasCallbacks(clearConfirmation)) dismissLiveAlert()
        if (intent?.action == ACTION_STOP) {
            cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (liveSession != null) return START_NOT_STICKY
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                startForeground(READY_ID, readyNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(READY_ID, readyNotification())
        } catch (e: Exception) {
            Murmur.update { it.copy(phase = Phase.Off, error = "Couldn't start Murmur: ${e.message}") }
            notifyTile(this)
            stopSelf()
            return START_NOT_STICKY
        }

        diskPool.execute {
            History.load(applicationContext)
            PersonalMemory.load(applicationContext)
            refreshPendingRetry(applicationContext)
            FailedClipStore.sweepOrphanedTempFiles(applicationContext.cacheDir)
        }
        netPool.execute {
            inputBufferBytes
            Prefs.warmCache(applicationContext)
            val active = Prefs.provider(applicationContext)
            val hasActiveKey = active != Provider.Offline && Prefs.apiKey(applicationContext, active).isNotBlank()
            if (active.google) {
                Gemini.warmUp()
                if (hasActiveKey) Gemini.warmUpNetwork(forLiveWebSocket = active == Provider.Live)
            }
            if (hasActiveKey && active == Provider.Groq) {
                GroqClient.warmUp()
            }
        }

        val phase = Murmur.state.value.phase
        if (phase.isActive || phase == Phase.Busy || loading) {
            return START_NOT_STICKY
        }

        val cloudReady = Prefs.useCloud(this)
        if (cloudReady) {
            val wasOff = phase != Phase.Ready
            report { it.copy(phase = idle, error = null, loadMs = null, backend = Engine.backend) }
            if (wasOff) notifyTile(this)
        } else if (phase != Phase.Ready || !Engine.isLoaded) {
            loadModel()
        }
        return START_NOT_STICKY
    }

    /** Ensures engine state matches updated settings (Hybrid vs Offline). */
    fun syncEngineWithPrefs() {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return
        val cloudReady = Prefs.useCloud(this)
        if (cloudReady) {
            if (Engine.isLoaded) worker.execute { Engine.unload() }
            val appCtx = applicationContext
            netPool.execute {
                val active = Prefs.provider(appCtx)
                val hasActiveKey = active != Provider.Offline && Prefs.apiKey(appCtx, active).isNotBlank()
                if (active.google && hasActiveKey) {
                    Gemini.warmUpNetwork(forLiveWebSocket = active == Provider.Live)
                }
                if (hasActiveKey && (active == Provider.Groq || Prefs.groqApiKey(appCtx).isNotBlank())) {
                    GroqClient.warmUp()
                }
            }
            report { it.copy(backend = null) }
        } else if (!Engine.isLoaded && Engine.isModelInstalled(this)) {
            loadModel()
        }
        notifyTile(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (shouldUnloadOnTrimMemory(level) && Murmur.state.value.phase == Phase.Ready && Engine.isLoaded) {
            worker.execute {
                if (Murmur.state.value.phase == Phase.Ready) {
                    Engine.unload()
                    report { it.copy(backend = null) }
                }
            }
        }
    }

    private fun loadModel() {
        if (!Engine.isModelInstalled(this)) {
            if (Prefs.useCloud(this)) {
                report { it.copy(phase = idle, error = null) }
            } else {
                report { it.copy(phase = Phase.Off, error = "No offline voice model installed.") }
                main.post { stopSelf() }
            }
            notifyTile(this)
            return
        }
        loading = true
        Murmur.update { it.copy(phase = Phase.Loading, error = null) }
        worker.execute {
            try {
                warmUpLocalModel()
            } finally {
                loading = false
                notifyTile(this)
            }
        }
    }

    private fun warmUpLocalModel() {
        if (destroyed) return
        val t0 = SystemClock.elapsedRealtime()
        try {
            val wasLoaded = Engine.isLoaded
            Engine.transcriber(this).run {
                try {
                    // Skip redundant dummy inference if loadNpu() just executed the safety probe;
                    // otherwise feed a single 560 ms Nemotron chunk without calling finish().
                    if (!Engine.lastLoadRanProbe) {
                        accept(Engine.SILENCE_560MS)
                    }
                } finally {
                    release()
                }
            }
            val ms = SystemClock.elapsedRealtime() - t0
            report {
                it.copy(
                    phase = idle,
                    loadMs = if (wasLoaded) it.loadMs ?: ms else ms,
                    backend = Engine.backend,
                )
            }
        } catch (e: Throwable) {
            if (Prefs.useCloud(this)) {
                report { it.copy(phase = idle, error = null) }
            } else {
                report { it.copy(phase = Phase.Off, error = "Couldn't load the voice model: ${e.message}") }
                main.post { stopSelf() }
            }
        }
    }

    /** Swaps in the offline model for updated backend settings (NPU or CPU). */
    fun reloadModel() {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return
        worker.execute { Engine.unload() }
        if (!Prefs.useCloud(this)) loadModel()
    }

    override fun onDestroy() {
        destroyed = true
        liveSession?.close()
        dismissLiveAlert()
        cancel()
        if (instance === this) instance = null
        Murmur.resetAudioLevel()
        Murmur.update {
            it.copy(
                phase = Phase.Off,
                partial = "",
                statusHint = "",
                recordingStartedAt = null,
                levels = emptyList(),
                isVoiceEdit = false,
            )
        }
        notifyTile(this)
        worker.execute { if (instance == null) Engine.unload() }
        super.onDestroy()
    }

    fun speedTest(onResult: (Result<SpeedResult>) -> Unit): Boolean {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return false
        Murmur.update { it.copy(phase = Phase.Busy) }
        worker.execute {
            val unloadAfter = Prefs.useCloud(this)
            val result = try {
                runCatching { SpeedTest.run(this) }
            } finally {
                if (unloadAfter) Engine.unload()
            }
            report {
                it.copy(
                    phase = if (it.phase == Phase.Busy) idle else it.phase,
                    backend = if (unloadAfter) null else (Engine.backend ?: it.backend),
                )
            }
            main.post { onResult(result) }
        }
        return true
    }

    /**
     * Starts listening; [onText] receives the final text on the main thread.
     * When [selectedText] is non-blank (user highlighted text in an app) and Cloud AI is active,
     * enters Voice-Edit mode and applies the spoken instruction directly to the selection.
     */
    internal fun listen(
        quick: Boolean = false,
        trace: SnapTrace? = null,
        appPackage: String? = null,
        beforeCursor: String? = null,
        selectedText: String? = null,
        onText: (String) -> Unit,
    ): Boolean = listenWithToken(quick, trace, appPackage, beforeCursor, selectedText, onText) != 0L

    internal fun listenWithToken(
        quick: Boolean = false,
        trace: SnapTrace? = null,
        appPackage: String? = null,
        beforeCursor: String? = null,
        selectedText: String? = null,
        onText: (String) -> Unit,
    ): Long {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return 0L
        if (main.hasCallbacks(clearConfirmation)) dismissLiveAlert()
        val id = nextSessionId.incrementAndGet()
        val s = Session(id, quick, trace).also { session = it }
        trace?.let { it.ready = it.elapsed() }
        val now = SystemClock.elapsedRealtime()
        // Never silently downgrade a requested voice edit into plain dictation.
        val voiceEdit = !selectedText.isNullOrBlank()
        Murmur.update {
            it.copy(
                phase = Phase.Listening,
                partial = "",
                statusHint = if (voiceEdit) "Say how to edit…" else "",
                recordingStartedAt = now,
                levels = emptyList(),
                error = null,
                isVoiceEdit = voiceEdit,
            )
        }
        worker.execute {
            try {
                runSession(s, appPackage, beforeCursor, selectedText?.takeIf { voiceEdit }, onText)
            } catch (e: Throwable) {
                s.recording = false
                s.cancelHandle.cancel()
                report {
                    it.copy(
                        phase = idle,
                        partial = "",
                        statusHint = "",
                        recordingStartedAt = null,
                        levels = emptyList(),
                        isVoiceEdit = false,
                        error = "Dictation failed: ${e.message}",
                    )
                }
            }
        }
        return id
    }

    internal fun isSessionActive(sessionId: Long): Boolean =
        session?.let { it.id == sessionId && !it.cancelled } == true

    internal fun finishSession(sessionId: Long): Boolean {
        val s = session ?: return false
        if (s.id != sessionId) return false
        if (s.finishAt < 0L) s.finishAt = SystemClock.elapsedRealtime()
        s.recording = false
        liveSession?.takeIf { it.ownsSession(sessionId) }?.onFinishRequested()
        return true
    }

    internal fun cancelSession(sessionId: Long): Boolean {
        val s = session ?: return false
        if (s.id != sessionId) return false
        s.cancelled = true
        s.recording = false
        s.google?.cancel()
        s.cancelHandle.cancel()
        return true
    }

    fun finish() {
        session?.id?.let(::finishSession)
    }

    fun cancel() {
        session?.let {
            it.cancelled = true
            it.recording = false
            it.google?.cancel()
            it.cancelHandle.cancel()
        }
    }

    private data class PreparedGemini(
        val provider: Provider,
        val language: Language,
        val style: CleanupStyle,
        val session: Gemini.Session,
        val stream: Gemini.Stream?,
    )

    private fun runSession(
        s: Session,
        appPackage: String?,
        beforeCursor: String?,
        selectedText: String?,
        onText: (String) -> Unit,
    ) {
        s.trace?.let { it.worker = it.elapsed() }
        if (s.cancelled) return resetToIdle()

        // Always decrypt and verify a real non-blank key on the worker before routing cloud audio.
        val activeProvider = Prefs.provider(this)
        val activeKey = if (activeProvider == Provider.Offline) "" else Prefs.apiKey(this, activeProvider).trim()
        val hasCloudKey = activeProvider != Provider.Offline && activeKey.isNotBlank()
        val keyFailed = activeProvider != Provider.Offline && Prefs.keyStatus(this, activeProvider) == KeyStatus.Failed

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Microphone permission is missing.")
            return
        }

        // Only the audio thread touches AudioRecord, from construction through release.
        // A plain Quick Dictate press captures even when offline, so the network lookup
        // can run in parallel. Edits and key errors still require a route decision first.
        prevReleaseDone?.let { latch ->
            if (!latch.await(2_000L, TimeUnit.MILLISECONDS)) {
                return fail("The microphone is busy or unavailable.")
            }
        }
        if (s.cancelled) return resetToIdle()
        val queue = LinkedBlockingQueue<FloatArray>()
        fun startMic(emitInputEnded: Boolean) {
            prevReleaseDone = s.releaseDone
            s.trace?.expectRelease()
            try {
                micExecutor.execute { record(s, queue, emitInputEnded) }
            } catch (e: Throwable) {
                s.releaseDone.countDown()
                s.trace?.markReleased()
                throw e
            }
        }

        val earlyMic = s.quick && selectedText == null && !keyFailed
        try {
            if (earlyMic) startMic(emitInputEnded = true)
            val route = chooseSessionRoute(
                useCloud = hasCloudKey,
                networkAvailable = isNetworkAvailable(s.trace),
                isGoogle = activeProvider.google,
                isVoiceEdit = selectedText != null,
                modelInstalled = { Engine.isModelInstalled(this) },
            )
            if (route == SessionRoute.RejectOfflineVoiceEdit) {
                fail(
                    if (keyFailed) "Add a Google AI Studio / Groq API key or download an offline model in Settings."
                    else "Voice editing needs a connection. Selection unchanged.",
                )
                return
            }
            if (route == SessionRoute.OfflineCaptureForRetry && keyFailed) {
                fail("Add a Google AI Studio / Groq API key or download an offline model in Settings.")
                return
            }
            if (route == SessionRoute.Gemini && Gemini.isOversizedSourceText(selectedText)) {
                fail("Selection unchanged.")
                return
            }

            if (!earlyMic) startMic(emitInputEnded = route == SessionRoute.OfflineTranscribe)
            when (route) {
                SessionRoute.RejectOfflineVoiceEdit -> Unit
                SessionRoute.Gemini -> {
                    val prepared = prepareGemini(s, selectedText, activeProvider, activeKey)
                        ?: return resetToIdle()
                    runGemini(s, queue, appPackage, beforeCursor, selectedText, prepared, onText)
                }
                SessionRoute.Groq -> {
                    s.trace?.provider = SnapTrace.GROQ
                    runCloudSession(s, queue, appPackage, beforeCursor, selectedText, activeKey, onText)
                }
                SessionRoute.OfflineTranscribe, SessionRoute.OfflineCaptureForRetry -> {
                    s.trace?.provider = SnapTrace.OFFLINE
                    runOfflineSession(s, queue, appPackage, onText)
                }
            }
        } catch (e: Throwable) {
            s.cancelled = true
            s.recording = false
            s.google?.cancel()
            s.cancelHandle.cancel()
            if (prevReleaseDone === s.releaseDone) runCatching { s.releaseDone.await(500, TimeUnit.MILLISECONDS) }
            throw e
        }
    }

    private fun prepareGemini(
        s: Session,
        selection: String?,
        provider: Provider,
        apiKey: String,
    ): PreparedGemini? {
        if (s.cancelled || apiKey.isBlank()) return null
        PersonalMemory.load(this)
        val language = Prefs.language(this)
        val style = Prefs.cleanupStyle(this)
        val options = Gemini.options(language, selection != null || style != CleanupStyle.Exact,
            PersonalMemory.geminiVocabulary(this), selection)
        val google = Gemini.Session(apiKey, options)
        s.google = google
        // A mic failure or cancel can race with the creation of the session.
        if (s.cancelled) {
            google.cancel()
            return null
        }
        val stream = if (provider == Provider.Live && selection == null) google.stream(
            onEndSent = { s.trace?.let { it.liveEnd = it.sinceStop() } },
        ) { partial ->
            if (session === s && !s.cancelled) report { it.copy(partial = partial) }
        } else null
        s.trace?.let { it.setupDone = it.elapsed() }
        return PreparedGemini(provider, language, style, google, stream)
    }

    private fun runGemini(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        appPackage: String?,
        beforeCursor: String?,
        selection: String?,
        prepared: PreparedGemini,
        onText: (String) -> Unit,
    ) {
        val (provider, language, style, google, initialStream) = prepared
        var stream = initialStream
        if (s.cancelled) {
            stream?.close()
            return resetToIdle()
        }
        s.trace?.provider = if (stream != null) SnapTrace.LIVE else SnapTrace.GEMINI
        val groqKey = Prefs.groqApiKey(this)
        val blocks = ArrayList<FloatArray>()
        val speechTracker = AudioEncoder.IncrementalSpeechTracker(trackNoise = s.quick)
        var lastSpeech = SystemClock.elapsedRealtime()
        var count = 0L
        var source = "Gemini"
        var raw = ""
        var finalText = ""
        var error: String? = null
        var stopped = lastSpeech
        var cachedBounds: AudioEncoder.SpeechBounds? = null
        var midRecordingLiveErr = 0
        var hadPreview = false
        var pendingEncode: FutureTask<EncodedAudio?>? = null
        var nextWarmup = 25L * SAMPLE_RATE
        try {
            while (true) {
                val block = queue.take()
                if (block === END) break
                if (s.cancelled || block === LIVE_INPUT_ENDED) continue
                blocks.add(block)
                count += block.size
                speechTracker.add(block)
                val adaptiveSil = maxOf(SILENCE_RMS, speechTracker.adaptiveThreshold())
                if (speechTracker.lastFrameRms >= adaptiveSil) lastSpeech = SystemClock.elapsedRealtime()
                if (SystemClock.elapsedRealtime() - lastSpeech >= AUTO_STOP_MS) s.recording = false
                // Refresh a batch connection during long recordings, off the stop path.
                if (stream == null && count >= nextWarmup) {
                    nextWarmup = count + 30L * SAMPLE_RATE
                    netPool.execute { if (!s.cancelled && s.recording) Gemini.warmUpNetwork(cooldownMs = 20_000L) }
                }
                if (stream?.send(block) == false) {
                    hadPreview = stream.hasPreview
                    midRecordingLiveErr = stream.failCode
                    s.trace?.let {
                        it.liveErr = midRecordingLiveErr
                        it.liveDroppedAt = count * 1000 / SAMPLE_RATE
                    }
                    stream.close()
                    stream = null
                    // A failed socket can leave the HTTP path cold. Warm it without sending audio.
                    netPool.execute { if (!s.cancelled) Gemini.warmUpNetwork(cooldownMs = 5_000L) }
                    report { it.copy(partial = "", statusHint = "Live unavailable · using Gemini") }
                }
            }
            if (s.cancelled) return resetToIdle()
            stopped = SystemClock.elapsedRealtime()
            val duration = count * 1000 / SAMPLE_RATE
            s.trace?.audioMs = duration
            // END is queued before mic release. Make just one decision, including interim
            // words and previews from a socket that failed while recording.
            val activeStream = stream
            // Send the last frames immediately on a known speech turn, without sorting
            // noise levels or waiting on the main thread's processing notification.
            val profile = if (hadPreview || activeStream?.hasPreview == true) {
                AudioEncoder.NoiseProfile.Unknown
            } else speechTracker.noiseProfile()
            hadPreview = hadPreview || activeStream?.hasPreview == true
            s.trace?.let {
                it.noise = profile.code
                if (activeStream != null) {
                    it.livePartial = if (activeStream.hasPartial) 1 else 0
                    it.liveInterim = if (activeStream.hasInterim) 1 else 0
                }
            }
            val hasAudioSpeech = hadPreview || (profile != AudioEncoder.NoiseProfile.Steady &&
                speechTracker.bounds().also { cachedBounds = it }.hasSpeech)
            val lowContrast = profile == AudioEncoder.NoiseProfile.LowContrast && !hadPreview
            if (s.micError != null || !hasAudioSpeech) {
                s.trace?.localSilence = s.micError == null
                error = s.micError ?: NO_WORDS
            } else {
                activeStream?.endInput()
                s.trace?.let { it.prepared = it.sinceStop() }
                report { it.copy(phase = Phase.Finishing, statusHint = "Transcribing…") }
                // Blocks are immutable after END. Share one local preparation across Live
                // recovery, both HTTP providers, offline fallback and failed-clip storage.
                val preparedAudio by lazy { AudioEncoder.prepareBlocks(blocks, cachedBounds) }
                lateinit var encode: FutureTask<EncodedAudio?>
                encode = FutureTask {
                    if (s.cancelled || encode.isCancelled) return@FutureTask null
                    val cpuStart = SystemClock.currentThreadTimeMillis()
                    s.trace?.let { it.encodeStart = it.sinceStop() }
                    try {
                        if (preparedAudio.samples.isEmpty()) null
                        else AudioEncoder.encodeUnlessCancelled(applicationContext, preparedAudio) {
                            s.cancelled || encode.isCancelled
                        }
                    } finally {
                        s.trace?.let {
                            it.encodeCpu = SystemClock.currentThreadTimeMillis() - cpuStart
                            it.encodeDone = it.sinceStop()
                        }
                    }
                }
                pendingEncode = encode
                fun getEncoded(): EncodedAudio? {
                    // Run immediately if no speculation started or the executor is busy.
                    // FutureTask guarantees that only one caller enters the codec.
                    encode.run()
                    return encode.get().takeUnless { s.cancelled }
                }

                val outcome = TranscriptionCascade.run(
                    hasLive = activeStream != null,
                    hasGroq = groqKey.isNotBlank(),
                    canOffline = { selection == null && Engine.isModelInstalled(this) },
                    isCancelled = { s.cancelled },
                    liveFailureCode = { activeStream?.failCode ?: 0 },
                    ambientEmptyTurn = { lowContrast && activeStream?.hasPreview == false },
                    tryLive = {
                        val liveRaw = activeStream!!.finish(duration, lowContrast) {
                            if (!s.cancelled) {
                                s.trace?.speculative = true
                                netPool.execute(encode)
                            }
                        }
                        s.trace?.let { it.liveDone = it.sinceStop() }
                        if (liveRaw.isBlank()) "" to ""
                        else liveRaw to PersonalMemory.applyDeterministic(this, liveRaw)
                    },
                    onLiveDone = { ok ->
                        if (ok) {
                            encode.cancel(false)
                            s.trace?.let { it.recognized = it.sinceStop() }
                        } else {
                            s.trace?.liveErr = activeStream?.failCode?.takeIf { it != 0 }
                                ?: Gemini.ERR_LIVE_EMPTY_RESULT
                        }
                    },
                    tryGeminiBatch = {
                        if (provider == Provider.Live && selection == null) {
                            s.trace?.batchRetry = true
                            report { it.copy(statusHint = "Retrying with Gemini…") }
                        }
                        val upload = getEncoded()
                        if (upload == null) {
                            "" to ""
                        } else {
                            val batchTimeout = Gemini.batchTimeoutMs(
                                audioMs = upload.durationMs,
                                fallbackWithGroq = (activeStream != null || midRecordingLiveErr != 0) && groqKey.isNotBlank(),
                            )
                            s.trace?.let { it.batchStart = it.sinceStop() }
                            val batchRaw = try {
                                google.transcribe(upload.bytes, upload.mimeType, upload.durationMs, batchTimeout)
                            } finally {
                                s.trace?.let { it.batchDone = it.sinceStop() }
                            }
                            if (batchRaw.isBlank()) "" to ""
                            else {
                                s.trace?.let { it.recognized = it.sinceStop() }
                                batchRaw to PersonalMemory.applyDeterministic(this, batchRaw)
                            }
                        }
                    },
                    onBatchFailure = { e -> s.trace?.batchErr = classifyGeminiError(e) },
                    tryGroq = {
                        val upload = getEncoded()
                        if (upload == null) {
                            Triple("", "", "Groq")
                        } else {
                            report { it.copy(statusHint = "Trying Groq…") }
                            s.trace?.groqRetry = true
                            s.trace?.let { it.groqStart = it.sinceStop() }
                            val groqOut = transcribeWithGroqFallback(
                                audio = upload,
                                apiKey = groqKey,
                                language = language,
                                style = style,
                                appPackage = appPackage,
                                beforeCursor = beforeCursor,
                                selectedText = selection,
                                cancel = s.cancelHandle,
                            )
                            if (groqOut.second.isNotBlank()) s.trace?.let { it.recognized = it.sinceStop() }
                            groqOut
                        }
                    },
                    onGroqFailure = { e -> s.trace?.groqErr = classifyGroqError(e) },
                    tryOffline = {
                        val prep = preparedAudio
                        if (prep.samples.isEmpty()) {
                            "" to ""
                        } else {
                            report { it.copy(statusHint = "Trying offline…") }
                            s.trace?.let { it.fallback = it.sinceStop() }
                            val local = transcribeLocally(
                                samples = prep.samples,
                                language = language,
                                unloadAfter = false,
                                transientFallback = true,
                                isCancelled = { s.cancelled },
                            )
                            s.trace?.offlineMode = when (local.backend) {
                                Backend.Npu -> SnapTrace.OFFLINE_NPU
                                Backend.Cpu -> SnapTrace.OFFLINE_CPU
                                null -> 0
                            }
                            if (local.cleaned.isNotBlank()) s.trace?.let { it.recognized = it.sinceStop() }
                            local.raw to local.cleaned
                        }
                    },
                    onOfflineFinally = { Engine.unload() },
                )

                if (outcome.cancelled || s.cancelled) return resetToIdle()
                if (outcome.finalText.isNotBlank()) {
                    raw = outcome.raw
                    finalText = outcome.finalText
                    source = if (selection != null && outcome.tier == CascadeTier.GeminiBatch) {
                        "Gemini Edit"
                    } else {
                        outcome.source
                    }
                } else if (outcome.primaryFailure != null) {
                    error = (outcome.primaryFailure as? Gemini.Failure)?.message
                        ?: "Gemini couldn't transcribe. Check your connection."
                    if (selection == null && !s.cancelled) {
                        saveFailedRecording(blocks, duration, appPackage, preparedAudio)
                    }
                }
            }
        } finally {
            pendingEncode?.cancel(false)
            stream?.close()
        }
        val duration = count * 1000 / SAMPLE_RATE
        val latency = SystemClock.elapsedRealtime() - stopped
        if (finalText.isNotBlank()) History.load(applicationContext)
        val resolvedAppLabel = if (finalText.isNotBlank()) History.resolveAppLabel(applicationContext, appPackage) else null
        main.post {
            if (s.cancelled) return@post resetToIdle()
            if (finalText.isNotBlank()) {
                s.trace?.let { it.delivering = it.sinceStop() }
                onText(finalText)
                History.addResolved(applicationContext, finalText, duration, resolvedAppLabel, source)
            } else if (error == null) error = NO_WORDS
            report {
                it.copy(phase = idle, partial = "", statusHint = "", levels = emptyList(),
                    recordingStartedAt = null, isVoiceEdit = false, error = error,
                    backend = Engine.backend,
                    lastSource = if (finalText.isBlank()) it.lastSource else source,
                    lastRawText = raw, lastLatencyMs = latency, lastAudioMs = duration)
            }
        }
    }

    private fun transcribeWithGroqFallback(
        audio: EncodedAudio,
        apiKey: String,
        language: Language,
        style: CleanupStyle,
        appPackage: String?,
        beforeCursor: String?,
        selectedText: String?,
        cancel: GroqClient.CancelHandle,
    ): Triple<String, String, String> {
        val preferFast = (language == Language.English) || Prefs.cloudModel(this) == CloudModel.Fast
        val autoTone = Prefs.autoAdaptTone(this)
        val appLabel = History.resolveAppLabel(this, appPackage)
        val stt = GroqClient.transcribeAudio(
            audio = audio,
            apiKey = apiKey,
            language = language,
            prompt = PersonalMemory.whisperPrompt(this),
            preferFast = preferFast,
            cancel = cancel,
        )
        val rawText = stt.text.trim()
        if (rawText.isBlank()) return Triple("", "", "Groq")
        val memoryCtx = PersonalMemory.llmContext(this)
        val skipLlm = CleanupGate.shouldSkipLlmCleanup(
            rawWhisperText = rawText,
            style = style,
            language = language,
            beforeCursor = beforeCursor,
            hasSelectedText = selectedText != null,
        )
        val cleaned = when {
            selectedText != null -> {
                report { it.copy(statusHint = "Editing selection…") }
                GroqClient.applyVoiceEdit(
                    selectedText = selectedText,
                    instruction = rawText,
                    apiKey = apiKey,
                    language = language,
                    appName = appLabel.takeIf { autoTone },
                    memoryContext = memoryCtx,
                    cancel = cancel,
                ).text
            }
            style != CleanupStyle.Exact && !skipLlm -> {
                report { it.copy(statusHint = "Polishing…") }
                runCatching {
                    GroqClient.cleanTranscript(
                        raw = rawText,
                        apiKey = apiKey,
                        style = style,
                        language = language,
                        appName = appLabel,
                        beforeCursor = beforeCursor,
                        memoryContext = memoryCtx,
                        autoAdaptTone = autoTone,
                        cancel = cancel,
                    ).text
                }.getOrElse { Cleanup.tidy(rawText, english = language != Language.Hindi) }
            }
            else -> Cleanup.tidy(rawText, english = language != Language.Hindi)
        }
        val finalText = PersonalMemory.applyDeterministic(this, cleaned)
        val src = if (selectedText != null) "Groq Edit" else "Groq"
        return Triple(rawText, finalText, src)
    }

    private fun runCloudSession(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        appPackage: String?,
        beforeCursor: String?,
        selectedText: String?,
        apiKey: String,
        onText: (String) -> Unit,
    ) {
        if (apiKey.isBlank()) {
            fail("Add a Google AI Studio / Groq API key or download an offline model in Settings.")
            return
        }
        val language = Prefs.language(this)
        val style = Prefs.cleanupStyle(this)
        val autoTone = Prefs.autoAdaptTone(this)
        val cloudModel = Prefs.cloudModel(this)
        val preferFast = cloudModel == CloudModel.Fast
        val appLabel = History.resolveAppLabel(this, appPackage)
        val isVoiceEdit = !selectedText.isNullOrBlank()
        History.load(applicationContext)
        val groqCancel = s.cancelHandle
        PersonalMemory.load(this)

        netPool.execute { GroqClient.warmUp() }

        val allChunks = ArrayList<FloatArray>()
        var totalSamples = 0
        val pendingSegment = ArrayList<FloatArray>()
        var pendingSamples = 0
        var silentMs = 0L
        var hadSpeech = false
        var lastSpeechMs = SystemClock.elapsedRealtime()
        val speechTracker = AudioEncoder.IncrementalSpeechTracker(trackNoise = s.quick)

        val chunkFutures = ArrayList<Future<String>>()
        val completedChunkTexts = ArrayList<String>()
        var lastCompletedTail = ""

        fun collectDoneChunks() {
            while (completedChunkTexts.size < chunkFutures.size && chunkFutures[completedChunkTexts.size].isDone) {
                val res = runCatching { chunkFutures[completedChunkTexts.size].get() }.getOrNull()
                if (res != null) {
                    completedChunkTexts += res
                    if (res.isNotBlank()) lastCompletedTail = res.takeLast(140)
                } else {
                    break
                }
            }
        }

        val drain = ArrayList<FloatArray>()
        while (true) {
            drain.add(queue.take())
            queue.drainTo(drain)
            val ended = drain.removeAll { it === END || it === LIVE_INPUT_ENDED }
            if (!s.cancelled) {
                val block = concat(drain)
                if (block.isNotEmpty()) {
                    if (totalSamples < MAX_AUDIO_SAMPLES) {
                        allChunks += block
                        totalSamples += block.size
                    }
                    pendingSegment += block
                    pendingSamples += block.size

                    speechTracker.add(block)
                    val adaptiveSil = maxOf(SILENCE_RMS, speechTracker.adaptiveThreshold())
                    val blockRms = speechTracker.lastFrameRms
                    val blockMs = block.size * 1000L / SAMPLE_RATE
                    if (blockRms >= adaptiveSil) {
                        hadSpeech = true
                        silentMs = 0L
                        lastSpeechMs = SystemClock.elapsedRealtime()
                    } else {
                        silentMs += blockMs
                    }

                    collectDoneChunks()

                    val shouldSplit = hadSpeech && !isVoiceEdit && (
                        (pendingSamples >= CHUNK_MIN_SAMPLES && silentMs >= CHUNK_PAUSE_MS) ||
                            (pendingSamples >= CHUNK_MAX_SAMPLES && silentMs >= CHUNK_DIP_MS) ||
                            pendingSamples >= CHUNK_HARD_MAX_SAMPLES
                        )
                    if (shouldSplit) {
                        val segBlocks = ArrayList(pendingSegment)
                        pendingSegment.clear()
                        pendingSamples = 0
                        val tailHint = lastCompletedTail
                        chunkFutures += netPool.submit(Callable {
                            val prepared = AudioEncoder.prepareBlocks(segBlocks)
                            if (prepared.samples.isEmpty() || s.cancelled) return@Callable ""
                            val encoded = AudioEncoder.encodeForUpload(this, prepared)
                            val prompt = PersonalMemory.whisperPrompt(this, tailHint)
                            GroqClient.transcribeAudio(
                                audio = encoded,
                                apiKey = apiKey,
                                language = language,
                                prompt = prompt,
                                preferFast = preferFast,
                                cancel = groqCancel,
                            ).text
                        })
                    }

                    if (s.recording && SystemClock.elapsedRealtime() - lastSpeechMs >= AUTO_STOP_MS) {
                        s.recording = false
                    }
                }
            }
            drain.clear()
            if (ended) break
        }

        if (s.cancelled) {
            groqCancel.cancel()
            chunkFutures.forEach { it.cancel(true) }
            resetToIdle()
            return
        }

        s.micError?.let { error ->
            groqCancel.cancel()
            chunkFutures.forEach { it.cancel(true) }
            return fail(error)
        }
        val audioMs = totalSamples * 1000L / SAMPLE_RATE
        s.trace?.audioMs = audioMs
        if (s.quick && chunkFutures.isEmpty()) {
            val profile = speechTracker.noiseProfile()
            s.trace?.noise = profile.code
            if (profile == AudioEncoder.NoiseProfile.Steady || !speechTracker.bounds().hasSpeech) {
                s.trace?.localSilence = true
                return fail(NO_WORDS)
            }
        }
        report { it.copy(phase = Phase.Finishing, statusHint = if (isVoiceEdit) "Editing…" else "Transcribing…") }
        val t0 = SystemClock.elapsedRealtime()

        var finalText = ""
        var rawTranscript = ""
        var sourceLabel = "Cloud"
        var shortSource = if (isVoiceEdit) "Voice Edit" else "Cloud"
        var cloudFailure: String? = null
        var tailFuture: Future<GroqClient.SttResult?>? = null

        try {
            s.trace?.let { it.prepared = it.sinceStop() }
            // When earlier background chunks are still in flight, submit the tail segment in
            // parallel on netPool immediately instead of blocking sequentially behind chunkFutures.
            if (pendingSamples > 0 && chunkFutures.isNotEmpty() && !s.cancelled) {
                val tailBlocks = ArrayList(pendingSegment)
                pendingSegment.clear()
                pendingSamples = 0
                val tailHint = lastCompletedTail.ifBlank { null }
                tailFuture = netPool.submit(Callable {
                    val prepared = AudioEncoder.prepareBlocks(tailBlocks)
                    if (prepared.samples.isEmpty() || s.cancelled) return@Callable null
                    val encoded = AudioEncoder.encodeForUpload(this, prepared)
                    val prompt = PersonalMemory.whisperPrompt(this, tailHint)
                    GroqClient.transcribeAudio(
                        audio = encoded,
                        apiKey = apiKey,
                        language = language,
                        prompt = prompt,
                        preferFast = preferFast,
                        cancel = groqCancel,
                    )
                })
            }

            val parts = ArrayList<String>()
            for (idx in chunkFutures.indices) {
                if (s.cancelled) throw GroqClient.CancelledException()
                val segText = if (idx < completedChunkTexts.size) completedChunkTexts[idx] else chunkFutures[idx].get()
                if (segText.isNotBlank()) parts += segText
            }

            if (tailFuture != null && !s.cancelled) {
                val stt = tailFuture.get()
                if (stt != null) {
                    if (stt.text.isNotBlank()) parts += stt.text
                    sourceLabel = if (stt.model == GroqClient.STT_MODEL_FAST) "Cloud · Turbo" else "Cloud · Whisper v3"
                }
            } else if (pendingSamples > 0 && !s.cancelled) {
                val prepared = AudioEncoder.prepareBlocks(pendingSegment)
                if (prepared.samples.isNotEmpty()) {
                    val encoded = AudioEncoder.encodeForUpload(this, prepared)
                    val tailContext = parts.lastOrNull()?.takeLast(140)
                    val prompt = PersonalMemory.whisperPrompt(this, tailContext)
                    val stt = GroqClient.transcribeAudio(
                        audio = encoded,
                        apiKey = apiKey,
                        language = language,
                        prompt = prompt,
                        preferFast = preferFast,
                        cancel = groqCancel,
                    )
                    if (stt.text.isNotBlank()) parts += stt.text
                    sourceLabel = if (stt.model == GroqClient.STT_MODEL_FAST) "Cloud · Turbo" else "Cloud · Whisper v3"
                }
            }

            s.trace?.let { it.recognized = it.sinceStop() }
            rawTranscript = parts.joinToString(" ").replace(MULTI_SPACE, " ").trim()

            if (rawTranscript.isNotBlank() && !s.cancelled) {
                val memoryCtx = PersonalMemory.llmContext(this)
                val skipLlm = CleanupGate.shouldSkipLlmCleanup(
                    rawWhisperText = rawTranscript,
                    style = style,
                    language = language,
                    beforeCursor = beforeCursor,
                    hasSelectedText = selectedText != null,
                )
                if (selectedText != null) {
                    report { it.copy(statusHint = "Editing selection…") }
                    val edited = GroqClient.applyVoiceEdit(
                        selectedText = selectedText,
                        instruction = rawTranscript,
                        apiKey = apiKey,
                        language = language,
                        appName = appLabel.takeIf { autoTone },
                        memoryContext = memoryCtx,
                        cancel = groqCancel,
                    )
                    finalText = PersonalMemory.applyDeterministic(this, edited.text)
                    sourceLabel = "Voice Edit · AI"
                } else if (style != CleanupStyle.Exact && !skipLlm) {
                    report { it.copy(statusHint = "Polishing…") }
                    val cleaned = runCatching {
                        GroqClient.cleanTranscript(
                            raw = rawTranscript,
                            apiKey = apiKey,
                            style = style,
                            language = language,
                            appName = appLabel,
                            beforeCursor = beforeCursor,
                            memoryContext = memoryCtx,
                            autoAdaptTone = autoTone,
                            cancel = groqCancel,
                        )
                    }.getOrNull()
                    if (cleaned != null) {
                        finalText = PersonalMemory.applyDeterministic(this, cleaned.text)
                        sourceLabel = "$sourceLabel + ${style.label}"
                    } else {
                        finalText = PersonalMemory.applyDeterministic(
                            this,
                            Cleanup.tidy(rawTranscript, english = language != Language.Hindi),
                        )
                    }
                } else {
                    finalText = PersonalMemory.applyDeterministic(
                        this,
                        Cleanup.tidy(rawTranscript, english = language != Language.Hindi),
                    )
                }
            }
        } catch (_: GroqClient.CancelledException) {
            groqCancel.cancel()
            chunkFutures.forEach { it.cancel(true) }
            tailFuture?.cancel(true)
            resetToIdle()
            return
        } catch (rawErr: Throwable) {
            // Cancel actual outstanding OkHttp Calls on sibling chunks/tail before offline fallback.
            groqCancel.cancel()
            chunkFutures.forEach { it.cancel(true) }
            tailFuture?.cancel(true)
            val e = if (rawErr is ExecutionException && rawErr.cause != null) rawErr.cause!! else rawErr
            if (s.cancelled) {
                resetToIdle()
                return
            }
            s.trace?.groqErr = classifyGroqError(e)
            if (!isVoiceEdit && Engine.isModelInstalled(this) && allChunks.isNotEmpty()) {
                report { it.copy(statusHint = "Offline fallback…") }
                s.trace?.let { it.fallback = it.sinceStop() }
                val prepared = AudioEncoder.prepareBlocks(allChunks)
                val fallback = runCatching {
                    transcribeLocally(
                        samples = if (prepared.samples.isNotEmpty()) prepared.samples else concat(allChunks),
                        language = language,
                        unloadAfter = true,
                        isCancelled = { s.cancelled },
                    )
                }.getOrNull()
                if (fallback != null) {
                    s.trace?.offlineMode = when (fallback.backend) {
                        Backend.Npu -> SnapTrace.OFFLINE_NPU
                        Backend.Cpu -> SnapTrace.OFFLINE_CPU
                        null -> 0
                    }
                    s.trace?.let { it.recognized = it.sinceStop() }
                    rawTranscript = fallback.raw
                    finalText = fallback.cleaned
                    sourceLabel = "Offline fallback · ${fallback.backend?.label ?: "Local"}"
                    shortSource = "Offline"
                } else {
                    cloudFailure = friendlyCloudError(e)
                    saveFailedRecording(allChunks, audioMs, appPackage, prepared.takeIf { it.samples.isNotEmpty() })
                }
            } else {
                cloudFailure = friendlyCloudError(e)
                if (!isVoiceEdit) saveFailedRecording(allChunks, audioMs, appPackage)
            }
        }

        val latency = SystemClock.elapsedRealtime() - t0
        val problem = when {
            finalText.isNotBlank() -> null
            cloudFailure != null -> cloudFailure
            s.micError != null -> s.micError
            else -> NO_WORDS
        }

        main.post {
            if (finalText.isNotBlank() && !s.cancelled) {
                s.trace?.let { it.delivering = it.sinceStop() }
                onText(finalText)
                History.addResolved(applicationContext, finalText, audioMs, appLabel, shortSource)
            }
            report {
                it.copy(
                    phase = idle,
                    partial = "",
                    statusHint = "",
                    recordingStartedAt = null,
                    levels = emptyList(),
                    isVoiceEdit = false,
                    backend = Engine.backend,
                    error = if (s.cancelled) null else problem,
                    lastSource = if (finalText.isNotBlank()) sourceLabel else it.lastSource,
                    lastRawText = if (finalText.isNotBlank()) rawTranscript else it.lastRawText,
                    lastLatencyMs = latency,
                    lastAudioMs = audioMs,
                )
            }
        }
    }

    private fun saveFailedRecording(
        chunks: List<FloatArray>,
        audioMs: Long,
        appPackage: String?,
        prepared: AudioEncoder.PreparedAudio? = null,
    ) {
        if (chunks.isEmpty() && prepared == null) return
        val ok = if (prepared != null) {
            FailedClipStore.savePrepared(cacheDir, prepared, audioMs, appPackage)
        } else {
            FailedClipStore.savePrepared(cacheDir, AudioEncoder.prepareBlocks(chunks), audioMs, appPackage)
        }
        if (ok) {
            report { it.copy(pendingRetryAudioMs = audioMs) }
        }
    }

    private data class LocalResult(val raw: String, val cleaned: String, val backend: Backend?)

    private fun transcribeLocally(
        samples: FloatArray,
        language: Language,
        unloadAfter: Boolean = false,
        transientFallback: Boolean = unloadAfter,
        isCancelled: () -> Boolean = { false },
    ): LocalResult {
        var t: Transcriber? = null
        return try {
            val transcriber = Engine.transcriber(this, transientFallback = transientFallback).also { t = it }
            val backend = transcriber.backend
            val english = backend != Backend.Npu || language == Language.English
            val raw = transcriber.transcribeBatch(samples, isCancelled = isCancelled)
            if (isCancelled()) {
                LocalResult("", "", backend)
            } else {
                val cleaned = PersonalMemory.applyDeterministic(this, Cleanup.tidy(raw, english))
                LocalResult(raw, cleaned, backend)
            }
        } finally {
            try { t?.release() } finally { if (unloadAfter) Engine.unload() }
        }
    }

    private fun runOfflineSession(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        appPackage: String?,
        onText: (String) -> Unit,
    ) {
        if (!Engine.isModelInstalled(this)) {
            // Still record audio if user is temporarily offline so they can retry once back online!
            val captured = ArrayList<FloatArray>()
            var samples = 0
            val drain = ArrayList<FloatArray>()
            while (true) {
                drain.add(queue.take())
                queue.drainTo(drain)
                val ended = drain.removeAll { it === END || it === LIVE_INPUT_ENDED }
                if (!s.cancelled) {
                    val c = concat(drain)
                    if (c.isNotEmpty() && samples < MAX_AUDIO_SAMPLES) {
                        captured += c
                        samples += c.size
                    }
                }
                drain.clear()
                if (ended) break
            }
            if (!s.cancelled) s.micError?.let { return fail(it) }
            if (!s.cancelled && samples > 0) {
                saveFailedRecording(captured, samples * 1000L / SAMPLE_RATE, appPackage)
            }
            if (s.cancelled) resetToIdle()
            else fail("You’re offline. Connect to the internet or download a model.")
            return
        }
        PersonalMemory.load(this)
        val unloadAfter = Prefs.useCloud(this)
        var transcriber: Transcriber? = null
        try {
            val t = Engine.transcriber(this, transientFallback = unloadAfter).also { transcriber = it }
            val loadedBackend = t.backend
            val english = loadedBackend != Backend.Npu || Prefs.language(this) == Language.English
            var samples = 0L
            var lastText = ""
            var lastChange = SystemClock.elapsedRealtime()
            val pending = ArrayList<FloatArray>()
            var earlyFinishRaw: String? = null
            var t0 = SystemClock.elapsedRealtime()
            while (true) {
                pending.add(queue.take())
                queue.drainTo(pending)
                var gotInputEnded = false
                var gotEnd = false
                val itPend = pending.iterator()
                while (itPend.hasNext()) {
                    val b = itPend.next()
                    if (b === END) {
                        gotEnd = true
                        itPend.remove()
                    } else if (b === LIVE_INPUT_ENDED) {
                        gotInputEnded = true
                        itPend.remove()
                    }
                }
                if (!s.cancelled) {
                    val chunk = concat(pending)
                    if (chunk.isNotEmpty()) {
                        samples += chunk.size
                        t.accept(chunk)?.let { raw ->
                            val text = PersonalMemory.applyDeterministic(
                                this,
                                Cleanup.tidy(raw, english, live = true),
                            ).takeUnless(Cleanup::isMissingInputReply).orEmpty()
                            if (text != lastText) {
                                lastText = text
                                lastChange = SystemClock.elapsedRealtime()
                                report { it.copy(partial = text) }
                            }
                        }
                        if (s.recording && SystemClock.elapsedRealtime() - lastChange >= AUTO_STOP_MS) {
                            s.recording = false
                        }
                    }
                    if (gotInputEnded && earlyFinishRaw == null && samples > 0) {
                        report { it.copy(phase = Phase.Finishing, statusHint = "Finishing…") }
                        t0 = SystemClock.elapsedRealtime()
                        s.trace?.let { it.prepared = it.sinceStop() }
                        earlyFinishRaw = t.finish(s.trailingQuietMs)
                    }
                }
                pending.clear()
                if (gotEnd) break
            }

            if (s.cancelled) {
                resetToIdle()
                return
            }
            s.micError?.let { return fail(it) }
            val raw = earlyFinishRaw ?: run {
                report { it.copy(phase = Phase.Finishing, statusHint = "Finishing…") }
                t0 = SystemClock.elapsedRealtime()
                s.trace?.let { it.prepared = it.sinceStop() }
                t.finish(s.trailingQuietMs)
            }
            val audioMs = samples * 1000 / SAMPLE_RATE
            s.trace?.audioMs = audioMs
            s.trace?.offlineMode = when (loadedBackend) {
                Backend.Npu -> SnapTrace.OFFLINE_NPU
                Backend.Cpu -> SnapTrace.OFFLINE_CPU
                null -> 0
            }
            s.trace?.let { it.recognized = it.sinceStop() }
            val text = PersonalMemory.applyDeterministic(this, Cleanup.tidy(raw, english))
            val latency = SystemClock.elapsedRealtime() - t0
            val problem = if (text.isBlank()) s.micError ?: NO_WORDS else null
            val srcLabel = "Offline · ${loadedBackend?.label ?: "Local"}"

            History.load(applicationContext)
            val resolvedAppLabel = if (text.isNotBlank()) History.resolveAppLabel(applicationContext, appPackage) else null
            main.post {
                if (text.isNotBlank() && !s.cancelled) {
                    s.trace?.let { it.delivering = it.sinceStop() }
                    onText(text)
                    History.addResolved(applicationContext, text, audioMs, resolvedAppLabel, "Offline")
                }
                report {
                    it.copy(
                        phase = idle,
                        partial = "",
                        statusHint = "",
                        recordingStartedAt = null,
                        levels = emptyList(),
                        isVoiceEdit = false,
                        backend = if (unloadAfter) null else Engine.backend,
                        error = if (s.cancelled) null else problem,
                        lastSource = if (text.isNotBlank()) srcLabel else it.lastSource,
                        lastRawText = if (text.isNotBlank()) raw else it.lastRawText,
                        lastLatencyMs = latency,
                        lastAudioMs = audioMs,
                    )
                }
            }
        } finally {
            try { transcriber?.release() } finally { if (unloadAfter) Engine.unload() }
        }
    }

    private fun resetToIdle() {
        Murmur.resetAudioLevel()
        report {
            it.copy(
                phase = idle,
                partial = "",
                statusHint = "",
                recordingStartedAt = null,
                levels = emptyList(),
                isVoiceEdit = false,
            )
        }
    }

    private fun record(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        emitInputEnded: Boolean,
    ) {
        val buf = FloatArray(MIC_READ_SAMPLES)
        var remaining = MAX_AUDIO_SAMPLES
        var quietMs = 0L
        var first = true
        var endSent = false
        var audioManager: AudioManager? = null
        var focusRequested = false
        var opened: AudioRecord? = null
        fun stoppedBeforeCapture() = s.cancelled || (s.quick && !s.recording)
        try {
            if (stoppedBeforeCapture()) return
            s.trace?.let { it.allocStart = it.elapsed() }
            val audio = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
                inputBufferBytes,
            )
            opened = audio
            s.trace?.let { it.allocated = it.elapsed() }
            if (audio.state != AudioRecord.STATE_INITIALIZED) {
                s.micError = "The microphone is busy or unavailable."
                return
            }
            if (stoppedBeforeCapture()) return
            val appCtx = applicationContext
            audioManager = getSystemService(AudioManager::class.java)
            // Request audio focus BEFORE opening mic capture so background music pauses before
            // the first PCM frame (zero speaker bleed into live stream).
            if (audioManager != null) {
                focusRequested = runCatching {
                    audioManager.requestAudioFocus(audioFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }.getOrDefault(false)
            }
            if (stoppedBeforeCapture()) return
            s.trace?.let { it.startCall = it.elapsed() }
            audio.startRecording()
            if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                s.micError = "The microphone is busy or unavailable."
                return
            }
            val started = SystemClock.uptimeMillis()
            s.trace?.let { it.mic = it.elapsed(started) }
            if (s.quick) {
                SnapMetrics.markMicStarted(started)
                hapticPool.execute {
                    if (session === s && s.recording && !s.cancelled && !destroyed) MicHaptics.tick(appCtx)
                }
            }
            var stopAt = Long.MAX_VALUE
            val vadTracker = AudioEncoder.IncrementalSpeechTracker()
            val meterWindow = MeterWindow()
            while (!s.cancelled) {
                if (!s.recording && stopAt == Long.MAX_VALUE) {
                    // Count from the press, not from the end of the next blocking read.
                    val finishAt = s.finishAt
                    val explicit = s.quick && finishAt >= 0L
                    val origin = if (explicit) finishAt else SystemClock.elapsedRealtime()
                    val tail = StopTail.duration(explicit, quietMs)
                    s.trace?.tailMs = tail
                    stopAt = origin + tail
                }
                val request = StopTail.samplesToRead(buf.size, stopAt, SystemClock.elapsedRealtime())
                if (request == 0) break
                val n = audio.read(buf, 0, request, AudioRecord.READ_BLOCKING)
                if (n < 0) {
                    s.micError = "The microphone stopped working."
                    break
                }
                if (n == 0) continue
                val take = minOf(n, remaining)
                val chunk = buf.copyOf(take)
                if (first) {
                    first = false
                    s.trace?.let { it.firstAudio = it.elapsed() }
                }
                val chunkRms = rms(chunk)
                vadTracker.add(chunk)
                val adaptiveSil = maxOf(SILENCE_RMS, vadTracker.adaptiveThreshold())
                if (chunkRms >= adaptiveSil) {
                    quietMs = 0L
                } else {
                    quietMs += take * 1000L / SAMPLE_RATE
                }
                remaining -= take
                queue.put(chunk)
                if (remaining == 0) break
                if (Murmur.hasAudioLevelCollectors || Murmur.hasMeterCollectors) {
                    meterWindow.add(chunk) { windowRms ->
                        val level = levelFromRms(windowRms)
                        Murmur.emitAudioLevel(level)
                        Murmur.emitMeterTick(level)
                    }
                }
            }
            s.trailingQuietMs = quietMs
            s.trace?.let { it.lastBuffer = it.sinceStop() }
            // Always recheck client silencing before stop/release so mid-recording mic takeover
            // (after earlier speech energy) is still detected accurately.
            if (!s.cancelled && s.micError == null) {
                if (runCatching { audio.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)) {
                    s.micError = "Another app is using the microphone."
                }
            }
            // Wake the transcription worker BEFORE HAL audio.stop()/release() so stop-to-text
            // overlaps with HAL teardown instead of stalling 25-100 ms behind it.
            if (emitInputEnded && !s.cancelled) queue.offer(LIVE_INPUT_ENDED)
            queue.offer(END)
            endSent = true
            if (s.quick && s.finishAt >= 0L && !first && !s.cancelled) {
                hapticPool.execute {
                    if (session === s && !s.cancelled && !destroyed) MicHaptics.tick(appCtx)
                }
            }
        } catch (_: SecurityException) {
            s.micError = "Microphone permission is missing."
        } catch (e: Exception) {
            s.micError = "The microphone is busy or unavailable."
        } finally {
            try {
                Murmur.resetAudioLevel()
                if (!endSent) {
                    queue.offer(END)
                    endSent = true
                }
                runCatching { opened?.stop() }
                runCatching { opened?.release() }
                s.trace?.let { it.released = it.sinceStop() }
                // Release audio focus immediately on mic close so Spotify/YouTube resume right away.
                if (focusRequested && audioManager != null) {
                    runCatching { audioManager.abandonAudioFocusRequest(audioFocusRequest) }
                }
            } finally {
                s.releaseDone.countDown()
                s.trace?.markReleased()
            }
        }
    }

    private fun isNetworkAvailable(trace: SnapTrace? = null): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        trace?.network = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 3
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
            else -> 4
        }
        return isUsableNetwork(
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isCaptivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
        )
    }

    private fun friendlyCloudError(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("401") || msg.contains("Invalid API Key", true) -> "Invalid Groq API key — check Settings"
            msg.contains("429") || msg.contains("rate", true) -> "Groq rate limit hit — try again shortly"
            msg.contains("Unable to resolve host", true) || msg.contains("Failed to connect", true) -> "No internet connection"
            msg.isNotBlank() -> "Cloud error: $msg"
            else -> "Cloud transcription failed"
        }
    }

    private fun concat(chunks: List<FloatArray>): FloatArray {
        if (chunks.isEmpty()) return FloatArray(0)
        if (chunks.size == 1) return chunks[0]
        val out = FloatArray(chunks.sumOf { it.size })
        var at = 0
        for (c in chunks) {
            c.copyInto(out, at)
            at += c.size
        }
        return out
    }

    private fun fail(message: String) {
        Murmur.resetAudioLevel()
        report {
            it.copy(
                phase = idle,
                partial = "",
                statusHint = "",
                recordingStartedAt = null,
                levels = emptyList(),
                isVoiceEdit = false,
                error = message,
            )
        }
    }

    private fun rms(chunk: FloatArray): Float {
        if (chunk.isEmpty()) return 0f
        var sum = 0.0
        for (s in chunk) sum += s * s
        return sqrt(sum / chunk.size).toFloat()
    }

    private fun levelFromRms(rmsValue: Float): Float {
        val db = 20 * log10(rmsValue + 1e-6)
        val x = ((db + 52) / 34).toFloat().coerceIn(0f, 1f)
        return x * sqrt(x)
    }

    // Let the next press start immediately. A lingering confirmation never owns the microphone.
    internal fun finishLiveAlert(copied: Boolean): Boolean {
        if (destroyed) return false
        if (copied && android.os.Build.VERSION.SDK_INT >= 36 &&
            LiveAlerts.showConfirmation(this, LiveAlerts.RECORDING)) {
            main.postDelayed(clearConfirmation, LiveAlerts.CONFIRMATION_MS)
            return true
        }
        dismissLiveAlert()
        return false
    }

    // The static foreground notification stays in place across recordings. Only the
    // temporary Live Alert goes away on finish, cancellation, fallback or service shutdown.
    private fun dismissLiveAlert() {
        main.removeCallbacks(clearConfirmation)
        getSystemService(NotificationManager::class.java).cancel(LiveAlerts.RECORDING)
    }

    private fun readyNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Murmur ready", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Murmur is ready to dictate"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, DictationService::class.java).setAction(ACTION_STOP),
            flags,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Murmur is ready")
            .setContentText("Open Murmur or choose the Murmur Voice keyboard")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Turn off", stop)
            .build()
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>?) {
        writer.println("DictationService phase=${Murmur.state.value.phase}")
        writer.println("QuickLiveAlert detached=${liveSession?.detached == true}")
        writer.println(SnapMetrics.summary())
        val days = args?.firstOrNull { it.startsWith("--snap-days=") }
            ?.substringAfter('=')?.toIntOrNull()?.coerceIn(1, SnapArchive.DAYS)
        val archive = SnapArchive.open(this)
        if (days == null) archive.recent(this).forEach { writer.println("SnapTiming $it") }
        else archive.forEach(days) { age, row -> writer.println("SnapTiming age=$age $row") }
    }
}

private val MULTI_SPACE = Regex("[ \\t]{2,}")
