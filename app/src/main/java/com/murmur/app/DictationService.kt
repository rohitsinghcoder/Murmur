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
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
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

internal fun isLiveServerFault(failCode: Int): Boolean =
    failCode == Gemini.ERR_LIVE_SERVER_ERROR ||
        failCode == 429 ||
        failCode in 500..599 ||
        failCode in 1011..1013

/**
 * Enforces the deterministic cloud-first fallback order:
 * Gemini Live -> Gemini normal -> Groq -> Local offline (last resort, unloaded in finally).
 * When Gemini Live fails with a server-side fault (1011-1013 / 429 / 5xx) and Groq is configured,
 * Groq is tried before Gemini normal to avoid stalling behind an overloaded Gemini backend.
 */
internal object TranscriptionCascade {
    fun run(
        hasLive: Boolean,
        hasGroq: Boolean,
        canOffline: Boolean,
        isCancelled: () -> Boolean,
        tryLive: () -> Pair<String, String>,
        tryGeminiBatch: () -> Pair<String, String>,
        tryGroq: () -> Triple<String, String, String>,
        tryOffline: () -> Pair<String, String>,
        preferGroqAfterLiveFailure: () -> Boolean = { false },
        onLiveDone: (ok: Boolean) -> Unit = {},
        onBatchFailure: (Throwable?) -> Unit = {},
        onGroqFailure: (Throwable?) -> Unit = {},
        onOfflineFinally: () -> Unit = {},
    ): CascadeOutcome {
        var groqFirst = false
        if (hasLive) {
            if (isCancelled()) return CascadeOutcome(cancelled = true)
            val (liveRaw, liveFinal) = tryLive()
            if (isCancelled()) return CascadeOutcome(cancelled = true)
            if (liveFinal.isNotBlank()) {
                onLiveDone(true)
                return CascadeOutcome(CascadeTier.Live, liveRaw, liveFinal, "Gemini Live")
            }
            onLiveDone(false)
            groqFirst = hasGroq && preferGroqAfterLiveFailure()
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

        if (groqFirst) {
            runGroq()?.let { return it }
            runBatch()?.let { return it }
        } else {
            runBatch()?.let { return it }
            runGroq()?.let { return it }
        }

        if (canOffline) {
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

internal fun chooseSessionRoute(
    useCloud: Boolean,
    networkAvailable: Boolean,
    isGoogle: Boolean,
    isVoiceEdit: Boolean,
    modelInstalled: Boolean,
): SessionRoute {
    val cloudOnline = useCloud && networkAvailable
    return when {
        isVoiceEdit && !cloudOnline -> SessionRoute.RejectOfflineVoiceEdit
        cloudOnline && isGoogle -> SessionRoute.Gemini
        cloudOnline -> SessionRoute.Groq
        modelInstalled -> SessionRoute.OfflineTranscribe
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
        val prepared = AudioEncoder.trimAndNormalize(samples)
        if (prepared.samples.size < SAMPLE_RATE / 2) return false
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

    fun wavBytesToFloats(bytes: ByteArray): FloatArray {
        if (bytes.size <= 44) return FloatArray(0)
        val count = (bytes.size - 44) / 2
        val buf = ByteBuffer.wrap(bytes, 44, count * 2).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(count) { buf.short / 32768f }
    }
}

/** Shares the recording and transcription lifecycle between the activity and voice keyboard. */
class DictationService : Service() {

    companion object {
        private const val ACTION_STOP = "com.murmur.app.STOP"
        private const val CHANNEL = "murmur"
        internal const val READY_ID = 1

        private val inputBufferBytes by lazy {
            max(AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
            ), SAMPLE_RATE * 4 * 2)
        }
        private const val AUTO_STOP_MS = 30_000L
        private const val MAX_AUDIO_SAMPLES = SAMPLE_RATE * 60 * 5

        private const val CHUNK_MIN_SAMPLES = SAMPLE_RATE * 18
        private const val CHUNK_MAX_SAMPLES = SAMPLE_RATE * 30
        private const val CHUNK_PAUSE_MS = 650L
        private const val CHUNK_DIP_MS = 250L
        private const val SILENCE_RMS = 0.008f
        private const val LEVELS = 48

        private val END = FloatArray(0)
        // Distinct identity: the Live stream can finalize while AudioRecord releases.
        private val LIVE_INPUT_ENDED = FloatArray(0)

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND)
                r.run()
            }, "murmur-worker")
        }

        private val netPool = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "murmur-net").apply { isDaemon = true }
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

                    if (provider.google && key.isNotBlank()) {
                        runCatching {
                            val options = Gemini.options(language, style != CleanupStyle.Exact,
                                PersonalMemory.snapshot.value.vocab.map { it.word })
                            val raw = Gemini.Session(key, options).transcribe(wavBytes, "audio/wav", audioMs)
                            if (raw.isNotBlank()) {
                                finalText = PersonalMemory.applyDeterministic(appCtx, raw)
                                source = "Gemini"
                            }
                        }.onFailure { lastErr = it }
                    }
                    if (finalText.isBlank() && groqKey.isNotBlank() && (provider == Provider.Groq || provider.google)) {
                        runCatching {
                            val audio = EncodedAudio(
                                bytes = wavBytes,
                                fileName = "retry.wav",
                                mimeType = "audio/wav",
                                durationMs = audioMs,
                                peakRms = 0.2f,
                            )
                            val stt = GroqClient.transcribeAudio(
                                audio = audio,
                                apiKey = groqKey,
                                language = language,
                                prompt = PersonalMemory.whisperPrompt(appCtx),
                                preferFast = Prefs.cloudModel(appCtx) == CloudModel.Fast,
                            )
                            val raw = stt.text.trim()
                            if (raw.isNotBlank()) {
                                finalText = if (style != CleanupStyle.Exact) {
                                    runCatching {
                                        GroqClient.cleanTranscript(
                                            raw = raw,
                                            apiKey = groqKey,
                                            style = style,
                                            language = language,
                                            appName = History.resolveAppLabel(appCtx, appPkg),
                                            beforeCursor = null,
                                            memoryContext = PersonalMemory.llmContext(appCtx),
                                            autoAdaptTone = Prefs.autoAdaptTone(appCtx),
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
                        val samples = wavBytesToFloats(wavBytes)
                        val t = Engine.transcriber(appCtx)
                        val english = Engine.backend != Backend.Npu || language == Language.English
                        val raw = try {
                            val step = SAMPLE_RATE / 20
                            var pos = 0
                            while (pos < samples.size) {
                                t.accept(samples.copyOfRange(pos, minOf(pos + step, samples.size)))
                                pos += step
                            }
                            t.finish()
                        } finally {
                            t.release()
                            if (unloadOffline) Engine.unload()
                        }
                        finalText = PersonalMemory.applyDeterministic(appCtx, Cleanup.tidy(raw, english))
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
            runCatching {
                TileService.requestListeningState(
                    ctx.applicationContext,
                    ComponentName(ctx.applicationContext, MurmurTileService::class.java),
                )
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val clearConfirmation = Runnable { dismissLiveAlert() }
    @Volatile internal var liveSession: QuickLiveSession? = null

    private class Session(val quick: Boolean, val trace: SnapTrace?) {
        @Volatile var finishAt = -1L
        @Volatile var recording = true
        @Volatile var cancelled = false
        @Volatile var micError: String? = null
        @Volatile var google: Gemini.Session? = null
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

        netPool.execute {
            inputBufferBytes
            Prefs.warmCache(applicationContext)
            History.load(applicationContext)
            PersonalMemory.load(applicationContext)
            refreshPendingRetry(applicationContext)
            if (Prefs.provider(applicationContext).google) {
                Gemini.warmUp()
                if (Prefs.useCloud(applicationContext)) Gemini.warmUpNetwork()
            }
        }

        val phase = Murmur.state.value.phase
        if (phase.isActive || phase == Phase.Busy || loading) {
            return START_NOT_STICKY
        }

        val cloudReady = Prefs.useCloud(this)
        if (cloudReady) {
            if (Prefs.provider(this) == Provider.Groq) netPool.execute { GroqClient.warmUp(Prefs.groqApiKey(this)) }
            report { it.copy(phase = idle, error = null, loadMs = null, backend = Engine.backend) }
            notifyTile(this)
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
            val active = Prefs.provider(this)
            if (active == Provider.Groq) netPool.execute { GroqClient.warmUp(Prefs.groqApiKey(this)) }
            else if (active.google) netPool.execute { Gemini.warmUpNetwork() }
            report { it.copy(backend = null) }
        } else if (!Engine.isLoaded && Engine.isModelInstalled(this)) {
            loadModel()
        }
        notifyTile(this)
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
                    accept(FloatArray(SAMPLE_RATE))
                    finish()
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
            val result = runCatching { SpeedTest.run(this) }
            report {
                it.copy(
                    phase = if (it.phase == Phase.Busy) idle else it.phase,
                    backend = Engine.backend ?: it.backend,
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
    ): Boolean {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return false
        if (main.hasCallbacks(clearConfirmation)) dismissLiveAlert()
        val s = Session(quick, trace).also { session = it }
        trace?.let { it.ready = it.elapsed() }
        val now = SystemClock.elapsedRealtime()
        val voiceEdit = !selectedText.isNullOrBlank() && Prefs.useCloud(this)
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
        return true
    }

    fun finish() {
        session?.let {
            if (it.finishAt < 0L) it.finishAt = SystemClock.elapsedRealtime()
            it.recording = false
        }
        liveSession?.onFinishRequested()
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
        val hadPartial: () -> Boolean,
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

        val route = chooseSessionRoute(
            useCloud = Prefs.useCloud(this),
            networkAvailable = isNetworkAvailable(),
            isGoogle = Prefs.provider(this).google,
            isVoiceEdit = selectedText != null,
            modelInstalled = Engine.isModelInstalled(this),
        )
        if (route == SessionRoute.RejectOfflineVoiceEdit) {
            fail("Voice editing needs a connection. Selection unchanged.")
            return
        }

        // Open Gemini Live WebSocket in parallel with AudioRecord allocation & startRecording()
        // so TLS/WS/setupComplete overlaps with mic hardware bring-up (~70-550 ms head start).
        var preparedGemini: PreparedGemini? = null
        if (route == SessionRoute.Gemini &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            PersonalMemory.load(this)
            val provider = Prefs.provider(this)
            val language = Prefs.language(this)
            val style = Prefs.cleanupStyle(this)
            val options = Gemini.options(
                language,
                selectedText != null || style != CleanupStyle.Exact,
                PersonalMemory.snapshot.value.vocab.map { it.word },
                selectedText,
            )
            val google = Gemini.Session(Prefs.apiKey(this, provider), options)
            s.google = google
            if (s.cancelled) {
                google.cancel()
                return resetToIdle()
            }
            var sawPartial = false
            val stream = if (provider == Provider.Live && selectedText == null) {
                google.stream { partial ->
                    if (partial.isNotBlank()) sawPartial = true
                    if (session === s && !s.cancelled) report { it.copy(partial = partial) }
                }
            } else null
            preparedGemini = PreparedGemini(provider, language, style, google, stream) { sawPartial }
        }

        val audio = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
                inputBufferBytes,
            )
        } catch (e: SecurityException) {
            preparedGemini?.session?.cancel()
            fail("Microphone permission is missing.")
            return
        } catch (e: IllegalArgumentException) {
            preparedGemini?.session?.cancel()
            fail("The microphone is busy or unavailable.")
            return
        }
        if (audio.state != AudioRecord.STATE_INITIALIZED) {
            audio.release()
            preparedGemini?.session?.cancel()
            fail("The microphone is busy or unavailable.")
            return
        }

        s.trace?.let { it.allocated = it.elapsed() }
        val queue = LinkedBlockingQueue<FloatArray>()
        val reader = Thread({ record(s, audio, queue) }, "murmur-mic")
        reader.start()

        val audioManager = getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        runCatching { audioManager.requestAudioFocus(focus) }

        try {
            when (route) {
                SessionRoute.RejectOfflineVoiceEdit -> Unit
                SessionRoute.Gemini -> runGemini(s, queue, appPackage, beforeCursor, selectedText, preparedGemini, onText)
                SessionRoute.Groq -> {
                    s.trace?.provider = SnapTrace.GROQ
                    runCloudSession(s, queue, reader, appPackage, beforeCursor, selectedText, onText)
                }
                SessionRoute.OfflineTranscribe, SessionRoute.OfflineCaptureForRetry -> {
                    s.trace?.provider = SnapTrace.OFFLINE
                    runOfflineSession(s, queue, reader, appPackage, onText)
                }
            }
        } catch (e: Throwable) {
            s.cancelled = true
            s.recording = false
            s.google?.cancel()
            s.cancelHandle.cancel()
            reader.join(500)
            throw e
        } finally {
            runCatching { audioManager.abandonAudioFocusRequest(focus) }
        }
    }

    private fun runGemini(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        appPackage: String?,
        beforeCursor: String?,
        selection: String?,
        prestarted: PreparedGemini?,
        onText: (String) -> Unit,
    ) {
        val provider: Provider
        val language: Language
        val style: CleanupStyle
        val google: Gemini.Session
        var sawPartial = false
        var stream: Gemini.Stream?
        val hadPartial: () -> Boolean

        if (prestarted != null) {
            provider = prestarted.provider
            language = prestarted.language
            style = prestarted.style
            google = prestarted.session
            stream = prestarted.stream
            hadPartial = prestarted.hadPartial
        } else {
            PersonalMemory.load(this)
            provider = Prefs.provider(this)
            language = Prefs.language(this)
            style = Prefs.cleanupStyle(this)
            val options = Gemini.options(language, selection != null || style != CleanupStyle.Exact,
                PersonalMemory.snapshot.value.vocab.map { it.word }, selection)
            google = Gemini.Session(Prefs.apiKey(this, provider), options)
            s.google = google
            if (s.cancelled) return resetToIdle()
            stream = if (provider == Provider.Live && selection == null) google.stream { partial ->
                if (partial.isNotBlank()) sawPartial = true
                if (session === s && !s.cancelled) report { it.copy(partial = partial) }
            } else null
            hadPartial = { sawPartial }
        }
        if (s.cancelled) {
            stream?.close()
            return resetToIdle()
        }
        s.trace?.provider = if (stream != null) SnapTrace.LIVE else SnapTrace.GEMINI
        val blocks = ArrayList<FloatArray>()
        var lastSpeech = SystemClock.elapsedRealtime()
        var count = 0L
        var source = "Gemini"
        var raw = ""
        var finalText = ""
        var error: String? = null
        var stopped = lastSpeech
        var speechDetected: Boolean? = null
        try {
            while (true) {
                val block = queue.take()
                if (block === END) break
                if (s.cancelled) continue
                if (block === LIVE_INPUT_ENDED) {
                    if (stream != null && count > 0) {
                        val hasAudioSpeech = hadPartial() || AudioEncoder.hasSpeech(blocks)
                        speechDetected = hasAudioSpeech
                        if (!hasAudioSpeech) {
                            stream.close()
                            stream = null
                        } else if (stream.endInput()) {
                            s.trace?.let { it.liveEnd = it.sinceStop() }
                        } else {
                            s.trace?.liveErr = stream.failCode
                        }
                    }
                    continue
                }
                blocks.add(block)
                count += block.size
                if (rms(block) >= SILENCE_RMS) lastSpeech = SystemClock.elapsedRealtime()
                if (SystemClock.elapsedRealtime() - lastSpeech >= AUTO_STOP_MS) s.recording = false
                if (stream?.send(block) == false) {
                    s.trace?.liveErr = stream.failCode
                    stream.close()
                    stream = null
                    report { it.copy(partial = "", statusHint = "Live unavailable · using Gemini") }
                }
            }
            if (s.cancelled) return resetToIdle()
            stopped = SystemClock.elapsedRealtime()
            val duration = count * 1000 / SAMPLE_RATE
            s.trace?.audioMs = duration
            val hasAudioSpeech = hadPartial() || speechDetected ?: AudioEncoder.hasSpeech(blocks)
            if (s.micError != null || !hasAudioSpeech) {
                error = s.micError ?: "Didn't catch any words"
            } else {
                report { it.copy(phase = Phase.Finishing, statusHint = "Transcribing…") }
                s.trace?.let { it.prepared = it.sinceStop() }
                val activeStream = stream
                val groqKey = Prefs.groqApiKey(this)
                // Lazily trim/normalize & encode ONLY when a batch/fallback tier actually needs it,
                // keeping the happy Gemini Live path zero-copy after stop.
                var preparedAudio: AudioEncoder.PreparedAudio? = null
                fun getPrepared(): AudioEncoder.PreparedAudio =
                    preparedAudio ?: AudioEncoder.trimAndNormalize(concat(blocks)).also { preparedAudio = it }
                var encodedAudio: EncodedAudio? = null
                fun getEncoded(): EncodedAudio? {
                    encodedAudio?.let { return it }
                    val prep = getPrepared()
                    if (prep.samples.isEmpty()) return null
                    return AudioEncoder.encodeForUpload(this, prep).also { encodedAudio = it }
                }

                val outcome = TranscriptionCascade.run(
                    hasLive = activeStream != null,
                    hasGroq = groqKey.isNotBlank(),
                    canOffline = selection == null && Engine.isModelInstalled(this),
                    isCancelled = { s.cancelled },
                    preferGroqAfterLiveFailure = { isLiveServerFault(activeStream?.failCode ?: 0) },
                    tryLive = {
                        val liveRaw = activeStream!!.finish(duration)
                        s.trace?.let { it.liveDone = it.sinceStop() }
                        if (liveRaw.isBlank()) "" to ""
                        else liveRaw to PersonalMemory.applyDeterministic(this, liveRaw)
                    },
                    onLiveDone = { ok ->
                        if (ok) {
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
                                fallbackWithGroq = activeStream != null && groqKey.isNotBlank(),
                            )
                            val batchRaw = google.transcribe(upload.bytes, upload.mimeType, upload.durationMs, batchTimeout)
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
                        val prep = getPrepared()
                        if (prep.samples.isEmpty()) {
                            "" to ""
                        } else {
                            report { it.copy(statusHint = "Trying offline…") }
                            s.trace?.let { it.fallback = it.sinceStop() }
                            val local = transcribeLocally(prep.samples, language, unloadAfter = false)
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
                    if (selection == null && !s.cancelled) saveFailedRecording(blocks, duration, appPackage)
                }
            }
        } finally {
            stream?.close()
        }
        val duration = count * 1000 / SAMPLE_RATE
        val latency = SystemClock.elapsedRealtime() - stopped
        main.post {
            if (s.cancelled) return@post resetToIdle()
            if (finalText.isNotBlank()) {
                s.trace?.let { it.delivering = it.sinceStop() }
                onText(finalText)
                History.add(this, finalText, duration, appPackage, source)
            } else if (error == null) error = "Didn't catch any words"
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
        val preferFast = Prefs.cloudModel(this) == CloudModel.Fast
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
            style != CleanupStyle.Exact -> {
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
        reader: Thread,
        appPackage: String?,
        beforeCursor: String?,
        selectedText: String?,
        onText: (String) -> Unit,
    ) {
        val apiKey = Prefs.groqApiKey(this)
        val language = Prefs.language(this)
        val style = Prefs.cleanupStyle(this)
        val autoTone = Prefs.autoAdaptTone(this)
        val cloudModel = Prefs.cloudModel(this)
        val preferFast = cloudModel == CloudModel.Fast
        val appLabel = History.resolveAppLabel(this, appPackage)
        val isVoiceEdit = !selectedText.isNullOrBlank()
        PersonalMemory.load(this)

        netPool.execute { GroqClient.warmUp(apiKey) }

        val allChunks = ArrayList<FloatArray>()
        var totalSamples = 0
        val pendingSegment = ArrayList<FloatArray>()
        var pendingSamples = 0
        var silentMs = 0L
        var hadSpeech = false
        var lastSpeechMs = SystemClock.elapsedRealtime()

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
            val ended = drain.removeAll { it === END }
            if (!s.cancelled) {
                val block = concat(drain)
                if (block.isNotEmpty()) {
                    if (totalSamples < MAX_AUDIO_SAMPLES) {
                        allChunks += block
                        totalSamples += block.size
                    }
                    pendingSegment += block
                    pendingSamples += block.size

                    val rms = rms(block)
                    val blockMs = block.size * 1000L / SAMPLE_RATE
                    if (rms >= SILENCE_RMS) {
                        hadSpeech = true
                        silentMs = 0L
                        lastSpeechMs = SystemClock.elapsedRealtime()
                    } else {
                        silentMs += blockMs
                    }

                    collectDoneChunks()

                    val shouldSplit = hadSpeech && !isVoiceEdit && (
                        (pendingSamples >= CHUNK_MIN_SAMPLES && silentMs >= CHUNK_PAUSE_MS) ||
                            (pendingSamples >= CHUNK_MAX_SAMPLES && silentMs >= CHUNK_DIP_MS)
                        )
                    if (shouldSplit) {
                        val segSamples = concat(pendingSegment)
                        pendingSegment.clear()
                        pendingSamples = 0
                        val tailHint = lastCompletedTail
                        chunkFutures += netPool.submit(Callable {
                            val prepared = AudioEncoder.trimAndNormalize(segSamples)
                            if (prepared.samples.isEmpty() || s.cancelled) return@Callable ""
                            val encoded = AudioEncoder.encodeForUpload(this, prepared)
                            val prompt = PersonalMemory.whisperPrompt(this, tailHint)
                            GroqClient.transcribeAudio(
                                audio = encoded,
                                apiKey = apiKey,
                                language = language,
                                prompt = prompt,
                                preferFast = preferFast,
                                cancel = s.cancelHandle,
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
            chunkFutures.forEach { it.cancel(true) }
            resetToIdle()
            return
        }

        val audioMs = totalSamples * 1000L / SAMPLE_RATE
        s.trace?.audioMs = audioMs
        report { it.copy(phase = Phase.Finishing, statusHint = if (isVoiceEdit) "Editing…" else "Transcribing…") }
        val t0 = SystemClock.elapsedRealtime()

        var finalText = ""
        var rawTranscript = ""
        var sourceLabel = "Cloud"
        var shortSource = if (isVoiceEdit) "Voice Edit" else "Cloud"
        var cloudFailure: String? = null

        try {
            s.trace?.let { it.prepared = it.sinceStop() }
            val parts = ArrayList<String>()
            for (idx in chunkFutures.indices) {
                if (s.cancelled) throw GroqClient.CancelledException()
                val segText = if (idx < completedChunkTexts.size) completedChunkTexts[idx] else chunkFutures[idx].get()
                if (segText.isNotBlank()) parts += segText
            }

            if (pendingSamples > 0 && !s.cancelled) {
                val tailPcm = concat(pendingSegment)
                val prepared = AudioEncoder.trimAndNormalize(tailPcm)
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
                        cancel = s.cancelHandle,
                    )
                    if (stt.text.isNotBlank()) parts += stt.text
                    sourceLabel = if (stt.model == GroqClient.STT_MODEL_FAST) "Cloud · Turbo" else "Cloud · Whisper v3"
                }
            }

            s.trace?.let { it.recognized = it.sinceStop() }
            rawTranscript = parts.joinToString(" ").replace(MULTI_SPACE, " ").trim()

            if (rawTranscript.isNotBlank() && !s.cancelled) {
                val memoryCtx = PersonalMemory.llmContext(this)
                if (selectedText != null) {
                    report { it.copy(statusHint = "Editing selection…") }
                    val edited = GroqClient.applyVoiceEdit(
                        selectedText = selectedText,
                        instruction = rawTranscript,
                        apiKey = apiKey,
                        language = language,
                        appName = appLabel.takeIf { autoTone },
                        memoryContext = memoryCtx,
                        cancel = s.cancelHandle,
                    )
                    finalText = PersonalMemory.applyDeterministic(this, edited.text)
                    sourceLabel = "Voice Edit · AI"
                } else if (style != CleanupStyle.Exact) {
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
                            cancel = s.cancelHandle,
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
            chunkFutures.forEach { it.cancel(true) }
            resetToIdle()
            return
        } catch (e: Throwable) {
            chunkFutures.forEach { it.cancel(true) }
            if (s.cancelled) {
                resetToIdle()
                return
            }
            s.trace?.groqErr = classifyGroqError(e)
            if (!isVoiceEdit && Engine.isModelInstalled(this) && allChunks.isNotEmpty()) {
                report { it.copy(statusHint = "Offline fallback…") }
                s.trace?.let { it.fallback = it.sinceStop() }
                val fallback = runCatching {
                    transcribeLocally(concat(allChunks), language, unloadAfter = Prefs.useCloud(this))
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
                    saveFailedRecording(allChunks, audioMs, appPackage)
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
            else -> "Didn't catch any words"
        }

        main.post {
            if (finalText.isNotBlank() && !s.cancelled) {
                s.trace?.let { it.delivering = it.sinceStop() }
                onText(finalText)
                History.add(this, finalText, audioMs, appPackage, shortSource)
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
    ) {
        if (chunks.isEmpty()) return
        if (FailedClipStore.save(cacheDir, concat(chunks), audioMs, appPackage)) {
            report { it.copy(pendingRetryAudioMs = audioMs) }
        }
    }

    private data class LocalResult(val raw: String, val cleaned: String, val backend: Backend?)

    private fun transcribeLocally(
        samples: FloatArray,
        language: Language,
        unloadAfter: Boolean = false,
    ): LocalResult {
        val t = Engine.transcriber(this)
        val backend = Engine.backend
        val english = backend != Backend.Npu || language == Language.English
        val step = SAMPLE_RATE / 20
        val raw = try {
            var pos = 0
            while (pos < samples.size) {
                val end = minOf(pos + step, samples.size)
                t.accept(samples.copyOfRange(pos, end))
                pos = end
            }
            t.finish()
        } finally {
            t.release()
            if (unloadAfter) Engine.unload()
        }
        val cleaned = PersonalMemory.applyDeterministic(this, Cleanup.tidy(raw, english))
        return LocalResult(raw, cleaned, backend)
    }

    private fun runOfflineSession(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        reader: Thread,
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
                val ended = drain.removeAll { it === END }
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
            val t = Engine.transcriber(this).also { transcriber = it }
            val loadedBackend = Engine.backend
            val english = loadedBackend != Backend.Npu || Prefs.language(this) == Language.English
            var samples = 0L
            var lastText = ""
            var lastChange = SystemClock.elapsedRealtime()
            val pending = ArrayList<FloatArray>()
            while (true) {
                pending.add(queue.take())
                queue.drainTo(pending)
                val ended = pending.removeAll { it === END }
                if (!s.cancelled) {
                    val chunk = concat(pending)
                    if (chunk.isNotEmpty()) {
                        samples += chunk.size
                        t.accept(chunk)?.let { raw ->
                            val text = PersonalMemory.applyDeterministic(
                                this,
                                Cleanup.tidy(raw, english, live = true),
                            )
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
                }
                pending.clear()
                if (ended) break
            }

            if (s.cancelled) {
                resetToIdle()
                return
            }
            report { it.copy(phase = Phase.Finishing, statusHint = "Finishing…") }
            val t0 = SystemClock.elapsedRealtime()
            val audioMs = samples * 1000 / SAMPLE_RATE
            s.trace?.audioMs = audioMs
            s.trace?.offlineMode = when (loadedBackend) {
                Backend.Npu -> SnapTrace.OFFLINE_NPU
                Backend.Cpu -> SnapTrace.OFFLINE_CPU
                null -> 0
            }
            s.trace?.let { it.prepared = it.sinceStop() }
            val raw = t.finish()
            s.trace?.let { it.recognized = it.sinceStop() }
            val text = PersonalMemory.applyDeterministic(this, Cleanup.tidy(raw, english))
            val latency = SystemClock.elapsedRealtime() - t0
            val problem = if (text.isBlank()) s.micError ?: "Didn't catch any words" else null
            val srcLabel = "Offline · ${loadedBackend?.label ?: "Local"}"

            main.post {
                if (text.isNotBlank() && !s.cancelled) {
                    s.trace?.let { it.delivering = it.sinceStop() }
                    onText(text)
                    History.add(this, text, audioMs, appPackage, "Offline")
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
            transcriber?.release()
            if (unloadAfter) Engine.unload()
        }
    }

    private fun resetToIdle() {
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

    private fun record(s: Session, audio: AudioRecord, queue: LinkedBlockingQueue<FloatArray>) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = FloatArray(SAMPLE_RATE / 20)
        val levels = ArrayDeque<Float>()
        var remaining = MAX_AUDIO_SAMPLES
        var quietMs = 0L
        var first = true
        try {
            if (s.cancelled) return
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
                main.post {
                    if (session === s && s.recording && !s.cancelled && !destroyed) MicHaptics.tick(this)
                }
            }
            var stopAt = Long.MAX_VALUE
            while (!s.cancelled) {
                if (!s.recording && stopAt == Long.MAX_VALUE) {
                    // Count from the press, not from the end of the next blocking read.
                    val finishAt = s.finishAt
                    val explicit = s.quick && finishAt >= 0L
                    val origin = if (explicit) finishAt else SystemClock.elapsedRealtime()
                    stopAt = origin + StopTail.duration(explicit, quietMs)
                }
                val request = StopTail.samplesToRead(buf.size, stopAt, SystemClock.elapsedRealtime())
                if (request == 0) break
                val n = audio.read(buf, 0, request, AudioRecord.READ_BLOCKING)
                if (n < 0) {
                    s.micError = "The microphone stopped working."
                    break
                }
                if (n == 0) continue
                val chunk = buf.copyOf(minOf(n, remaining))
                if (first) {
                    first = false
                    s.trace?.let { it.firstAudio = it.elapsed() }
                }
                if (s.quick) quietMs = if (rms(chunk) < SILENCE_RMS) quietMs + n * 1000L / SAMPLE_RATE else 0L
                remaining -= chunk.size
                queue.put(chunk)
                if (remaining == 0) break
                levels.addLast(level(chunk))
                if (levels.size > LEVELS) levels.removeFirst()
                Murmur.update { it.copy(levels = levels.toList()) }
            }
            s.trace?.let { it.lastBuffer = it.sinceStop() }
            // The Gemini worker consumes this marker in FIFO order. Still wait for END
            // and the usual audio validity checks before accepting any transcript.
            if (s.google != null && !s.cancelled) queue.offer(LIVE_INPUT_ENDED)
            if (s.quick && s.finishAt >= 0L && !first && !s.cancelled) main.post {
                if (session === s && !s.cancelled && !destroyed) MicHaptics.tick(this)
            }
            if (runCatching { audio.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)) {
                s.micError = "Another app is using the microphone."
            }
        } catch (e: Exception) {
            s.micError = "The microphone is busy or unavailable."
        } finally {
            runCatching { audio.stop() }
            audio.release()
            s.trace?.let { it.released = it.sinceStop() }
            queue.put(END)
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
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

    private fun level(chunk: FloatArray): Float {
        val db = 20 * log10(rms(chunk) + 1e-6)
        val x = ((db + 52) / 34).toFloat().coerceIn(0f, 1f)
        return x * sqrt(x)
    }

    // Let the next press start immediately. A lingering confirmation never owns the microphone.
    internal fun finishLiveAlert(copied: Boolean) {
        if (destroyed) return
        if (copied && android.os.Build.VERSION.SDK_INT >= 36 &&
            LiveAlerts.showConfirmation(this, LiveAlerts.RECORDING)) {
            main.postDelayed(clearConfirmation, LiveAlerts.CONFIRMATION_MS)
        } else dismissLiveAlert()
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
        SnapTrace.read(this).forEach { writer.println("SnapTiming $it") }
    }
}

private val MULTI_SPACE = Regex("[ \\t]{2,}")
