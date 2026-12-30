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
import android.net.Network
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
        canOffline: () -> Boolean,
        isCancelled: () -> Boolean,
        tryLive: () -> Pair<String, String>,
        tryGeminiBatch: () -> Pair<String, String>,
        tryGroq: () -> Triple<String, String, String>,
        tryOffline: () -> Pair<String, String>,
        liveFailureCode: () -> Int = { 0 },
        priorLiveFailureCode: Int = 0,
        onLiveDone: (ok: Boolean) -> Unit = {},
        onBatchFailure: (Throwable?) -> Unit = {},
        onGroqFailure: (Throwable?) -> Unit = {},
        onOfflineFinally: () -> Unit = {},
    ): CascadeOutcome {
        var groqFirst = !hasLive && hasGroq && isLiveServerFault(priorLiveFailureCode)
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
            if (code == Gemini.ERR_LIVE_NO_SPEECH) return CascadeOutcome()
            groqFirst = hasGroq && isLiveServerFault(code)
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

internal fun isFastUplink(
    hasWifiOrEthernet: Boolean,
    linkUpstreamBandwidthKbps: Int,
    isMetered: Boolean,
): Boolean =
    (hasWifiOrEthernet && (linkUpstreamBandwidthKbps <= 0 || linkUpstreamBandwidthKbps >= 3_000)) ||
        (!isMetered && linkUpstreamBandwidthKbps >= 5_000) ||
        linkUpstreamBandwidthKbps >= 15_000

/** True for any explicit user stop (Quick Dictate, Snap Key, MurmurKeyboard, or MainActivity). */
internal fun isExplicitStop(finishAt: Long): Boolean = finishAt >= 0L

/** Suppresses DictationState partial copies when a detached Live Alert has no visible transcript UI. */
internal fun shouldEmitDetachedPartial(liveDetached: Boolean): Boolean = !liveDetached

/**
 * Batches 20 ms mic reads into 280 ms (4,480-sample) buffers before offline sherpa-onnx JNI calls
 * (14x fewer JNI crossings while staying an exact 1/2 divisor of Nemotron's 560 ms chunk step).
 */
internal class OfflineChunkBatcher(private val targetSamples: Int = SAMPLE_RATE * 280 / 1000) {
    private val buf = FloatArray(targetSamples.coerceAtLeast(1))
    private var pos = 0

    fun add(chunk: FloatArray, onBatch: (FloatArray) -> Unit) {
        if (chunk.isEmpty()) return
        if (pos == 0 && chunk.size >= buf.size) {
            onBatch(chunk)
            return
        }
        var offset = 0
        while (offset < chunk.size) {
            val take = minOf(buf.size - pos, chunk.size - offset)
            chunk.copyInto(buf, pos, offset, offset + take)
            pos += take
            offset += take
            if (pos == buf.size) {
                pos = 0
                onBatch(buf)
            }
        }
    }

    fun flush(onBatch: (FloatArray) -> Unit) {
        if (pos == 0) return
        val tail = buf.copyOf(pos)
        pos = 0
        onBatch(tail)
    }
}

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

        private val netPool get() = AppExecutors.netPool

        internal val diskPool get() = AppExecutors.bgDiskPool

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
                    val fastUplink = instance?.cachedFastUplink ?: false
                    var lastErr: Throwable? = null
                    var decodedSamples: FloatArray? = null
                    fun getSamples(): FloatArray = decodedSamples ?: wavBytesToFloats(wavBytes).also { decodedSamples = it }
                    var compressedUpload: EncodedAudio? = null
                    fun getUpload(): EncodedAudio {
                        compressedUpload?.let { return it }
                        val sampleEst = (audioMs * SAMPLE_RATE / 1000L).toInt()
                        val encoded = if (AudioEncoder.shouldCompress(sampleEst, SAMPLE_RATE, fastUplink)) {
                            AudioEncoder.encodeForUpload(
                                appCtx,
                                AudioEncoder.PreparedAudio(getSamples(), 0.2f),
                                fastUplink = fastUplink,
                            )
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
                            t = Engine.transcriber(appCtx, transientFallback = unloadOffline, htpPerfMode = true)
                            val english = t.backend != Backend.Npu || language == Language.English
                            t.transcribeBatch(samples) to english
                        } finally {
                            try { t?.release() } finally {
                                if (unloadOffline) Engine.unload()
                                else if (Engine.backend == Backend.Npu) Engine.scheduleIdleUnload()
                            }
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
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var cachedNetworkAvailable = true
    @Volatile private var cachedFastUplink = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val idle get() = if (destroyed) Phase.Off else Phase.Ready

    private fun report(change: (DictationState) -> DictationState) {
        val current = instance
        if (current == null || current === this) Murmur.update(change)
    }

    private fun updateNetworkFromCapabilities(caps: NetworkCapabilities?) {
        if (caps == null) {
            cachedNetworkAvailable = false
            cachedFastUplink = false
            return
        }
        cachedNetworkAvailable = isUsableNetwork(
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isCaptivePortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
        )
        cachedFastUplink = isFastUplink(
            hasWifiOrEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            linkUpstreamBandwidthKbps = caps.linkUpstreamBandwidthKbps,
            isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        )
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            updateNetworkFromCapabilities(cm.activeNetwork?.let(cm::getNetworkCapabilities))
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    updateNetworkFromCapabilities(caps)
                }

                override fun onLost(network: Network) {
                    val activeCaps = runCatching { cm.activeNetwork?.let(cm::getNetworkCapabilities) }.getOrNull()
                    updateNetworkFromCapabilities(activeCaps)
                }

                override fun onUnavailable() {
                    cachedNetworkAvailable = false
                    cachedFastUplink = false
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        networkCallbackRegistered = false
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    private fun scheduleNpuIdleUnloadIfNeeded() {
        if (Engine.backend == Backend.Npu && !Prefs.useCloud(this)) {
            Engine.scheduleIdleUnload {
                if (!destroyed && Murmur.state.value.phase == Phase.Ready) {
                    report { it.copy(backend = Engine.backend) }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        registerNetworkCallback()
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
            if (hasActiveKey && (active == Provider.Groq || Prefs.hasApiKey(applicationContext, Provider.Groq))) {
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
                if (hasActiveKey && (active == Provider.Groq || Prefs.hasApiKey(appCtx, Provider.Groq))) {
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
            Engine.transcriber(this, htpPerfMode = true).run {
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
            scheduleNpuIdleUnloadIfNeeded()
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
        unregisterNetworkCallback()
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
                if (unloadAfter) Engine.unload() else scheduleNpuIdleUnloadIfNeeded()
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

        val route = chooseSessionRoute(
            useCloud = hasCloudKey,
            networkAvailable = isNetworkAvailable(),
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

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Microphone permission is missing.")
            return
        }
        // Prepare vocabulary, credentials and the socket while Android opens the mic.
        // The reader can queue early PCM even if setup is still running.
        val setup = if (route == SessionRoute.Gemini) {
            FutureTask { prepareGemini(s, selectedText, activeProvider, activeKey) }.also(netPool::execute)
        } else null
        if (route == SessionRoute.Groq) {
            netPool.execute { GroqClient.warmUp() }
        }

        val audioManager = getSystemService(AudioManager::class.java)
        var focusFuture: Future<Boolean>? = null

        fun abandonFocusIfGranted() {
            val f = focusFuture ?: return
            focusFuture = null
            val am = audioManager ?: return
            AppExecutors.fastWarmPool.execute {
                if (runCatching { f.get(300, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                    runCatching { am.abandonAudioFocusRequest(audioFocusRequest) }
                }
            }
        }

        fun micUnavailable(message: String) {
            s.cancelled = true
            setup?.cancel(false)
            s.google?.cancel()
            abandonFocusIfGranted()
            fail(message)
        }

        // Preserve stop-time HAL release overlap while serializing the NEXT allocation after release.
        prevReleaseDone?.let { latch ->
            if (!latch.await(2_000L, TimeUnit.MILLISECONDS)) {
                return micUnavailable("The microphone is busy or unavailable.")
            }
        }
        if (s.cancelled) {
            setup?.cancel(false)
            s.google?.cancel()
            return resetToIdle()
        }

        // Overlap AudioManager focus request with AudioRecord HAL allocation so background media
        // pauses before audio.startRecording() with zero added start-to-mic latency.
        if (audioManager != null) {
            focusFuture = AppExecutors.fastWarmPool.submit(Callable {
                runCatching {
                    audioManager.requestAudioFocus(audioFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }.getOrDefault(false)
            })
        }

        s.trace?.let { it.allocStart = it.elapsed() }
        val audio = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
                inputBufferBytes,
            )
        } catch (e: SecurityException) {
            return micUnavailable("Microphone permission is missing.")
        } catch (e: IllegalArgumentException) {
            return micUnavailable("The microphone is busy or unavailable.")
        }
        if (audio.state != AudioRecord.STATE_INITIALIZED) {
            audio.release()
            return micUnavailable("The microphone is busy or unavailable.")
        }

        s.trace?.let { it.allocated = it.elapsed() }
        val queue = LinkedBlockingQueue<FloatArray>()
        val emitInputEnded = setup != null || route == SessionRoute.OfflineTranscribe
        prevReleaseDone = s.releaseDone
        s.trace?.expectRelease()
        val handedOffFocus = focusFuture
        focusFuture = null
        try {
            micExecutor.execute {
                record(s, audio, queue, emitInputEnded = emitInputEnded, audioManager = audioManager, focusFuture = handedOffFocus)
            }
        } catch (_: Throwable) {
            focusFuture = handedOffFocus
            runCatching { audio.release() }
            s.releaseDone.countDown()
            s.trace?.markReleased()
            return micUnavailable("The microphone is busy or unavailable.")
        }

        try {
            when (route) {
                SessionRoute.RejectOfflineVoiceEdit -> Unit
                SessionRoute.Gemini -> {
                    // FutureTask runs once. If the pool is busy we can take over a queued task.
                    checkNotNull(setup).run()
                    val prepared = setup.get() ?: return resetToIdle()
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
            runCatching { s.releaseDone.await(500, TimeUnit.MILLISECONDS) }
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
            if (session === s && !s.cancelled && shouldEmitDetachedPartial(liveSession?.detached == true)) {
                report { it.copy(partial = partial) }
            }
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
        // Zero-IPC presence check on happy Live path; only decrypt Groq key if fallback actually runs.
        val hasGroqConfigured = Prefs.hasApiKey(this, Provider.Groq)
        var cachedGroqKey: String? = null
        fun resolveGroqKey(): String = cachedGroqKey ?: Prefs.groqApiKey(this).also { cachedGroqKey = it }
        val blocks = ArrayList<FloatArray>()
        val speechTracker = AudioEncoder.IncrementalSpeechTracker()
        var lastSpeech = SystemClock.elapsedRealtime()
        var adaptiveSil = SILENCE_RMS
        var framesSinceThresh = 0
        var count = 0L
        var source = "Gemini"
        var raw = ""
        var finalText = ""
        var error: String? = null
        var stopped = lastSpeech
        var cachedBounds: AudioEncoder.SpeechBounds? = null
        var speechDetected: Boolean? = null
        var midRecordingLiveErr = 0
        try {
            while (true) {
                val block = queue.take()
                if (block === END) break
                if (s.cancelled) continue
                if (block === LIVE_INPUT_ENDED) {
                    if (stream != null && count > 0) {
                        val hasPartial = stream.hasPartial
                        s.trace?.livePartial = if (hasPartial) 1 else 0
                        val hasAudioSpeech = hasPartial ||
                            (cachedBounds ?: speechTracker.bounds().also { cachedBounds = it }).hasSpeech
                        speechDetected = hasAudioSpeech
                        if (!hasAudioSpeech) {
                            stream.close()
                            stream = null
                        } else if (!stream.endInput()) {
                            s.trace?.liveErr = stream.failCode
                        }
                    }
                    continue
                }
                blocks.add(block)
                count += block.size
                speechTracker.add(block)
                if (framesSinceThresh == 0) {
                    adaptiveSil = maxOf(SILENCE_RMS, speechTracker.adaptiveThreshold())
                }
                if (++framesSinceThresh >= 5) framesSinceThresh = 0
                if (speechTracker.lastFrameRms >= adaptiveSil) lastSpeech = SystemClock.elapsedRealtime()
                if (SystemClock.elapsedRealtime() - lastSpeech >= AUTO_STOP_MS) s.recording = false
                if (stream?.send(block) == false) {
                    midRecordingLiveErr = stream.failCode
                    s.trace?.liveErr = midRecordingLiveErr
                    stream.close()
                    stream = null
                    // Proactively warm Groq connection while user finishes speaking so fallback is instant.
                    if (hasGroqConfigured) netPool.execute { GroqClient.warmUp() }
                    report { it.copy(partial = "", statusHint = "Live unavailable · using Gemini") }
                }
            }
            if (s.cancelled) return resetToIdle()
            stopped = SystemClock.elapsedRealtime()
            val duration = count * 1000 / SAMPLE_RATE
            s.trace?.audioMs = duration
            val hasAudioSpeech = speechDetected ?: (
                stream?.hasPartial == true ||
                    (cachedBounds ?: speechTracker.bounds().also { cachedBounds = it }).hasSpeech
                )
            if (s.micError != null || !hasAudioSpeech) {
                s.trace?.localSilence = s.micError == null
                error = s.micError ?: "Didn't catch any words"
            } else {
                report { it.copy(phase = Phase.Finishing, statusHint = "Transcribing…") }
                s.trace?.let { it.prepared = it.sinceStop() }
                val activeStream = stream
                // Lazily trim/normalize & encode ONLY when a batch/fallback tier actually needs it,
                // keeping the happy Gemini Live path zero-copy after stop.
                var preparedAudio: AudioEncoder.PreparedAudio? = null
                fun getPrepared(): AudioEncoder.PreparedAudio =
                    preparedAudio ?: AudioEncoder.prepareBlocks(blocks, cachedBounds).also { preparedAudio = it }
                var encodedAudio: EncodedAudio? = null
                fun getEncoded(): EncodedAudio? {
                    encodedAudio?.let { return it }
                    val prep = getPrepared()
                    if (prep.samples.isEmpty()) return null
                    return AudioEncoder.encodeForUpload(this, prep, fastUplink = cachedFastUplink)
                        .also { encodedAudio = it }
                }

                val outcome = TranscriptionCascade.run(
                    hasLive = activeStream != null,
                    hasGroq = hasGroqConfigured,
                    canOffline = { selection == null && Engine.isModelInstalled(this) },
                    isCancelled = { s.cancelled },
                    liveFailureCode = { activeStream?.failCode ?: 0 },
                    priorLiveFailureCode = midRecordingLiveErr,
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
                                fallbackWithGroq = (activeStream != null || midRecordingLiveErr != 0) && hasGroqConfigured,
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
                        val groqKey = resolveGroqKey()
                        val upload = if (groqKey.isNotBlank()) getEncoded() else null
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
            stream?.close()
        }
        val duration = count * 1000 / SAMPLE_RATE
        val latency = SystemClock.elapsedRealtime() - stopped
        main.post {
            if (s.cancelled) return@post resetToIdle()
            if (finalText.isNotBlank()) {
                s.trace?.let { it.delivering = it.sinceStop() }
                onText(finalText)
                History.addAsync(applicationContext, finalText, duration, appPackage, source)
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
        val groqCancel = s.cancelHandle
        PersonalMemory.load(this)

        val allChunks = ArrayList<FloatArray>()
        var totalSamples = 0
        val pendingSegment = ArrayList<FloatArray>()
        var pendingSamples = 0
        var silentMs = 0L
        var hadSpeech = false
        var lastSpeechMs = SystemClock.elapsedRealtime()
        val speechTracker = AudioEncoder.IncrementalSpeechTracker()
        var adaptiveSil = SILENCE_RMS
        var framesSinceThresh = 0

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
                    if (framesSinceThresh == 0) {
                        adaptiveSil = maxOf(SILENCE_RMS, speechTracker.adaptiveThreshold())
                    }
                    if (++framesSinceThresh >= 5) framesSinceThresh = 0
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
                        val fastUp = cachedFastUplink
                        chunkFutures += netPool.submit(Callable {
                            val prepared = AudioEncoder.prepareBlocks(segBlocks)
                            if (prepared.samples.isEmpty() || s.cancelled) return@Callable ""
                            val encoded = AudioEncoder.encodeForUpload(this, prepared, fastUplink = fastUp)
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
                val fastUp = cachedFastUplink
                tailFuture = netPool.submit(Callable {
                    val prepared = AudioEncoder.prepareBlocks(tailBlocks)
                    if (prepared.samples.isEmpty() || s.cancelled) return@Callable null
                    val encoded = AudioEncoder.encodeForUpload(this, prepared, fastUplink = fastUp)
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
                    val encoded = AudioEncoder.encodeForUpload(this, prepared, fastUplink = cachedFastUplink)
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
            else -> "Didn't catch any words"
        }

        main.post {
            if (finalText.isNotBlank() && !s.cancelled) {
                s.trace?.let { it.delivering = it.sinceStop() }
                onText(finalText)
                History.addAsync(
                    applicationContext,
                    finalText,
                    audioMs,
                    appPackage,
                    shortSource,
                    preResolvedAppLabel = appLabel,
                )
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
            val transcriber = Engine.transcriber(
                this,
                transientFallback = transientFallback,
                htpPerfMode = true,
            ).also { t = it }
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
            val t = Engine.transcriber(
                this,
                transientFallback = unloadAfter,
                htpPerfMode = true,
            ).also { transcriber = it }
            val loadedBackend = t.backend
            val english = loadedBackend != Backend.Npu || Prefs.language(this) == Language.English
            var samples = 0L
            var lastText = ""
            var lastChange = SystemClock.elapsedRealtime()
            val pending = ArrayList<FloatArray>()
            val batcher = OfflineChunkBatcher()
            var earlyFinishRaw: String? = null
            var t0 = SystemClock.elapsedRealtime()

            fun feedAccept(feed: FloatArray) {
                t.accept(feed)?.let { raw ->
                    val text = PersonalMemory.applyDeterministic(
                        this,
                        Cleanup.tidy(raw, english, live = true),
                    ).takeUnless(Cleanup::isMissingInputReply).orEmpty()
                    if (text != lastText) {
                        lastText = text
                        lastChange = SystemClock.elapsedRealtime()
                        if (shouldEmitDetachedPartial(liveSession?.detached == true)) {
                            report { it.copy(partial = text) }
                        }
                    }
                }
            }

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
                        batcher.add(chunk, ::feedAccept)
                        if (s.recording && SystemClock.elapsedRealtime() - lastChange >= AUTO_STOP_MS) {
                            s.recording = false
                        }
                    }
                    if (gotInputEnded && earlyFinishRaw == null && samples > 0) {
                        batcher.flush(::feedAccept)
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
                batcher.flush(::feedAccept)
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
            val problem = if (text.isBlank()) s.micError ?: "Didn't catch any words" else null
            val srcLabel = "Offline · ${loadedBackend?.label ?: "Local"}"

            main.post {
                if (text.isNotBlank() && !s.cancelled) {
                    s.trace?.let { it.delivering = it.sinceStop() }
                    onText(text)
                    History.addAsync(applicationContext, text, audioMs, appPackage, "Offline")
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
            try {
                transcriber?.release()
            } finally {
                if (unloadAfter) Engine.unload() else scheduleNpuIdleUnloadIfNeeded()
            }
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
        audio: AudioRecord,
        queue: LinkedBlockingQueue<FloatArray>,
        emitInputEnded: Boolean,
        audioManager: AudioManager? = getSystemService(AudioManager::class.java),
        focusFuture: Future<Boolean>? = null,
    ) {
        val buf = FloatArray(MIC_READ_SAMPLES)
        var remaining = MAX_AUDIO_SAMPLES
        var quietMs = 0L
        var first = true
        var sawZeroEnergyFrame = false
        var endSent = false
        var focusRequested = false
        var focusWaitTimedOut = false
        val appCtx = applicationContext
        try {
            if (s.cancelled) return
            // Collect overlapped audio focus result BEFORE opening mic capture so background music
            // pauses before the first PCM frame without adding Binder latency to start-to-mic.
            if (focusFuture != null) {
                try {
                    focusRequested = focusFuture.get(150L, TimeUnit.MILLISECONDS)
                } catch (_: Throwable) {
                    focusWaitTimedOut = true
                }
            } else if (audioManager != null) {
                focusRequested = runCatching {
                    audioManager.requestAudioFocus(audioFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }.getOrDefault(false)
            }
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
                AppExecutors.fastWarmPool.execute {
                    if (session === s && s.recording && !s.cancelled && !destroyed) MicHaptics.tick(appCtx)
                }
            }
            var stopAt = Long.MAX_VALUE
            val vadTracker = AudioEncoder.IncrementalSpeechTracker()
            val meterWindow = MeterWindow()
            var adaptiveSil = SILENCE_RMS
            var framesSinceThresh = 0
            while (!s.cancelled) {
                if (!s.recording && stopAt == Long.MAX_VALUE) {
                    // Count from the explicit user stop for ALL entry points (Snap Key, Quick Dictate,
                    // MurmurKeyboard, MainActivity); preserve FULL_MS for non-explicit auto-stops.
                    val finishAt = s.finishAt
                    val explicit = isExplicitStop(finishAt)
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
                vadTracker.add(chunk)
                val chunkRms = if (take == MIC_READ_SAMPLES) vadTracker.lastFrameRms else rms(chunk)
                if (chunkRms < 1e-6f) sawZeroEnergyFrame = true
                if (framesSinceThresh == 0) {
                    adaptiveSil = maxOf(SILENCE_RMS, vadTracker.adaptiveThreshold())
                }
                if (++framesSinceThresh >= 5) framesSinceThresh = 0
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
            // Gate AudioService Binder IPC on zero-energy frames only (AudioFlinger zeroes PCM
            // whenever another app silences our client, including mid-recording mic takeovers).
            if (!s.cancelled && s.micError == null && (first || sawZeroEnergyFrame)) {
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
                AppExecutors.fastWarmPool.execute {
                    if (session === s && !s.cancelled && !destroyed) MicHaptics.tick(appCtx)
                }
            }
        } catch (e: Exception) {
            s.micError = "The microphone is busy or unavailable."
        } finally {
            try {
                Murmur.resetAudioLevel()
                if (!endSent) {
                    queue.offer(END)
                    endSent = true
                }
                runCatching { audio.stop() }
                runCatching { audio.release() }
                s.trace?.let { it.released = it.sinceStop() }
                // Release audio focus immediately on mic close so Spotify/YouTube resume right away.
                if (audioManager != null) {
                    if (focusRequested) {
                        runCatching { audioManager.abandonAudioFocusRequest(audioFocusRequest) }
                    } else if (focusWaitTimedOut && focusFuture != null) {
                        AppExecutors.fastWarmPool.execute {
                            if (runCatching { focusFuture.get(300L, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                                runCatching { audioManager.abandonAudioFocusRequest(audioFocusRequest) }
                            }
                        }
                    }
                }
            } finally {
                s.releaseDone.countDown()
                s.trace?.markReleased()
            }
        }
    }

    private fun isNetworkAvailable(): Boolean {
        if (networkCallbackRegistered) return cachedNetworkAvailable
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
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
