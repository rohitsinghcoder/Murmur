package com.murmur.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Foreground service of type "microphone". Android only lets an app use the mic from the
 * background if such a service was started while the app was on screen, so the user starts
 * this once from the app and the bubble can then dictate in any app.
 *
 * Supports two modes seamlessly:
 * - Hybrid (default when Groq key is set): instant startup (0 ms), progressive Groq Whisper v3
 *   STT + context-aware Smart LLM Cleanup + Personal Dictionary, with automatic on-device
 *   Nemotron fallback if offline or API fails (zero lost words).
 * - Offline: 100% on-device Nemotron (NPU or CPU) + deterministic cleanup + Personal Dictionary.
 */
class DictationService : Service() {

    companion object {
        private const val ACTION_STOP = "com.murmur.app.STOP"
        private const val CHANNEL = "murmur"
        private const val NOTIFICATION_ID = 1

        /** Audio kept after the stop tap, for a word still being finished. */
        private const val TAIL_MS = 220L

        /** A dictation with no speech activity for this long stops automatically. */
        private const val AUTO_STOP_MS = 30_000L

        /** Hard audio buffer cap (5 minutes @ 16 kHz) to bound memory use. */
        private const val MAX_AUDIO_SAMPLES = SAMPLE_RATE * 60 * 5

        /** Progressive cloud chunking thresholds for long dictations. */
        private const val CHUNK_MIN_SAMPLES = SAMPLE_RATE * 18
        private const val CHUNK_MAX_SAMPLES = SAMPLE_RATE * 30
        private const val CHUNK_PAUSE_MS = 650L
        private const val CHUNK_DIP_MS = 250L
        private const val SILENCE_RMS = 0.008f

        /** Waveform bars kept: the widest waveform (the app's try-it box) shows this many. */
        private const val LEVELS = 48

        /** Marks the end of the recording in the audio queue. */
        private val END = FloatArray(0)

        /**
         * Serializes all dictation and local-model jobs across service lifetimes.
         */
        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND)
                r.run()
            }, "murmur-worker")
        }

        /** Background pool for TLS warm-up and progressive cloud chunk uploads. */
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
    }

    private val main = Handler(Looper.getMainLooper())

    /** Per-dictation flags and network cancellation handle. */
    private class Session {
        @Volatile var recording = true
        @Volatile var cancelled = false
        @Volatile var micError: String? = null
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
        if (intent?.action == ACTION_STOP) {
            cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) {
            Murmur.update { it.copy(phase = Phase.Off, error = "Couldn't start Murmur: ${e.message}") }
            stopSelf()
            return START_NOT_STICKY
        }

        // Load personal dictionary off the main thread immediately.
        netPool.execute { PersonalMemory.load(applicationContext) }

        val phase = Murmur.state.value.phase
        if (phase.isActive || phase == Phase.Busy || loading) {
            return START_NOT_STICKY
        }

        val cloudReady = Prefs.useCloud(this)
        val wantLocalPreload = !cloudReady || Prefs.liveLocalPreview(this)
        if (cloudReady) {
            val key = Prefs.groqApiKey(this)
            netPool.execute { GroqClient.warmUp(key) }
        }

        if (!wantLocalPreload) {
            // Hybrid Cloud mode: instant 0 ms Ready! Local model loads lazily only if offline.
            report { it.copy(phase = idle, error = null, loadMs = null, backend = Engine.backend) }
        } else if (phase != Phase.Ready || !Engine.isLoaded) {
            loadModel()
        }
        return START_NOT_STICKY
    }

    /** Ensures engine state matches updated settings (Hybrid vs Offline, NPU vs CPU, Live Preview). */
    fun syncEngineWithPrefs() {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return
        val cloudReady = Prefs.useCloud(this)
        val wantLocal = !cloudReady || Prefs.liveLocalPreview(this)
        if (cloudReady) {
            val key = Prefs.groqApiKey(this)
            netPool.execute { GroqClient.warmUp(key) }
        }
        if (wantLocal && !Engine.isLoaded && Engine.isModelInstalled(this)) {
            loadModel()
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
            return
        }
        loading = true
        Murmur.update { it.copy(phase = Phase.Loading, error = null) }
        worker.execute {
            try {
                warmUpLocalModel()
            } finally {
                loading = false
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
        if (!Prefs.useCloud(this) || Prefs.liveLocalPreview(this)) {
            loadModel()
        }
    }

    override fun onDestroy() {
        destroyed = true
        cancel()
        if (instance === this) instance = null
        Murmur.update {
            it.copy(phase = Phase.Off, partial = "", statusHint = "", recordingStartedAt = null, levels = emptyList())
        }
        worker.execute { if (instance == null) Engine.unload() }
        super.onDestroy()
    }

    /** Runs the offline model speed test exclusively on the worker. */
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
     * Starts listening; [onText] receives the final transcript on the main thread.
     * [appPackage] and [beforeCursor] (never from password fields) let Smart AI cleanup match
     * the target app's style and sentence continuation seamlessly.
     */
    fun listen(
        appPackage: String? = null,
        beforeCursor: String? = null,
        onText: (String) -> Unit,
    ): Boolean {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return false
        val s = Session().also { session = it }
        val now = SystemClock.elapsedRealtime()
        Murmur.update {
            it.copy(
                phase = Phase.Listening,
                partial = "",
                statusHint = "",
                recordingStartedAt = now,
                levels = emptyList(),
                error = null,
            )
        }
        worker.execute {
            try {
                runSession(s, appPackage, beforeCursor, onText)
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
                        error = "Dictation failed: ${e.message}",
                    )
                }
            }
        }
        return true
    }

    /** Stops listening and delivers the transcript. */
    fun finish() {
        session?.recording = false
    }

    /** Stops listening and aborts any in-flight local decode or cloud HTTP request immediately. */
    fun cancel() {
        session?.let {
            it.cancelled = true
            it.recording = false
            it.cancelHandle.cancel()
        }
    }

    private fun runSession(
        s: Session,
        appPackage: String?,
        beforeCursor: String?,
        onText: (String) -> Unit,
    ) {
        val audio = try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
            )
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
                max(minBuf, SAMPLE_RATE * 4 * 2),
            )
        } catch (e: SecurityException) {
            fail("Microphone permission is missing.")
            return
        } catch (e: IllegalArgumentException) {
            fail("The microphone is busy or unavailable.")
            return
        }
        if (audio.state != AudioRecord.STATE_INITIALIZED) {
            audio.release()
            fail("The microphone is busy or unavailable.")
            return
        }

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

        val useCloud = Prefs.useCloud(this) && isNetworkAvailable()
        try {
            if (useCloud) {
                runCloudSession(s, queue, reader, appPackage, beforeCursor, onText)
            } else {
                runOfflineSession(s, queue, reader, appPackage, onText)
            }
        } catch (e: Throwable) {
            s.cancelled = true
            s.recording = false
            s.cancelHandle.cancel()
            reader.join(500)
            throw e
        } finally {
            runCatching { audioManager.abandonAudioFocusRequest(focus) }
        }
    }

    // ---- Hybrid Cloud Session (Groq Whisper v3 + Smart AI Cleanup + Auto Offline Fallback) ----

    private fun runCloudSession(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        reader: Thread,
        appPackage: String?,
        beforeCursor: String?,
        onText: (String) -> Unit,
    ) {
        val apiKey = Prefs.groqApiKey(this)
        val language = Prefs.language(this)
        val style = Prefs.cleanupStyle(this)
        val cloudModel = Prefs.cloudModel(this)
        val preferFast = cloudModel == CloudModel.Fast
        val appLabel = History.resolveAppLabel(this, appPackage)
        PersonalMemory.load(this)

        // Pre-warm TLS socket while the user speaks.
        netPool.execute { GroqClient.warmUp(apiKey) }

        // Optional local live preview if the user enabled it and the local model is already loaded.
        var localPreview: Transcriber? = if (Prefs.liveLocalPreview(this) && Engine.isLoaded) {
            runCatching { Engine.transcriber(this) }.getOrNull()
        } else null
        val previewEnglish = Engine.backend != Backend.Npu || language == Language.English

        val allChunks = ArrayList<FloatArray>()
        var totalSamples = 0
        val pendingSegment = ArrayList<FloatArray>()
        var pendingSamples = 0
        var silentMs = 0L
        var hadSpeech = false
        var lastSpeechMs = SystemClock.elapsedRealtime()

        // Background futures for progressive chunking on long (>18 s) dictations.
        val chunkFutures = ArrayList<Future<String>>()
        val completedChunkTexts = ArrayList<String>()
        var lastCompletedTail = ""

        fun refreshLivePartialFromChunks() {
            while (completedChunkTexts.size < chunkFutures.size && chunkFutures[completedChunkTexts.size].isDone) {
                val res = runCatching { chunkFutures[completedChunkTexts.size].get() }.getOrNull()
                if (res != null) {
                    completedChunkTexts += res
                    if (res.isNotBlank()) lastCompletedTail = res.takeLast(140)
                } else {
                    break
                }
            }
            if (localPreview == null && completedChunkTexts.isNotEmpty()) {
                val joined = completedChunkTexts.filter { it.isNotBlank() }.joinToString(" ")
                if (joined.isNotBlank()) report { it.copy(partial = joined) }
            }
        }

        try {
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

                        // Optional live local preview while recording.
                        localPreview?.accept(block)?.let { raw ->
                            val preview = PersonalMemory.applyDeterministic(
                                this,
                                Cleanup.tidy(raw, previewEnglish, live = true),
                            )
                            if (preview.isNotBlank()) report { it.copy(partial = preview) }
                        }

                        refreshLivePartialFromChunks()

                        // Progressive cloud chunk dispatch for long dictations: keeps final stop latency tiny!
                        val shouldSplit = hadSpeech && (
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

                        // Auto-stop if mic stayed quiet for 30 s.
                        if (s.recording && SystemClock.elapsedRealtime() - lastSpeechMs >= AUTO_STOP_MS) {
                            s.recording = false
                        }
                    }
                }
                drain.clear()
                if (ended) break
            }
        } finally {
            localPreview?.release()
            localPreview = null
        }

        if (s.cancelled) {
            chunkFutures.forEach { it.cancel(true) }
            report { it.copy(phase = idle, partial = "", statusHint = "", recordingStartedAt = null, levels = emptyList()) }
            return
        }

        val audioMs = totalSamples * 1000L / SAMPLE_RATE
        report { it.copy(phase = Phase.Finishing, statusHint = "Transcribing…") }
        val t0 = SystemClock.elapsedRealtime()

        var finalText = ""
        var rawTranscript = ""
        var sourceLabel = "Cloud"
        var shortSource = "Cloud"
        var cloudFailure: String? = null

        try {
            val parts = ArrayList<String>()
            // Collect already-completed and in-flight progressive chunks in order.
            for (idx in chunkFutures.indices) {
                if (s.cancelled) throw GroqClient.CancelledException()
                val segText = if (idx < completedChunkTexts.size) {
                    completedChunkTexts[idx]
                } else {
                    chunkFutures[idx].get()
                }
                if (segText.isNotBlank()) parts += segText
            }

            // Transcribe the remaining tail audio (or the entire clip for normal <18 s dictations).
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

            rawTranscript = parts.joinToString(" ").replace(MULTI_SPACE, " ").trim()

            if (rawTranscript.isNotBlank() && !s.cancelled) {
                if (style != CleanupStyle.Exact) {
                    report { it.copy(statusHint = "Polishing…", partial = rawTranscript) }
                    val memoryCtx = PersonalMemory.llmContext(this)
                    val cleaned = runCatching {
                        GroqClient.cleanTranscript(
                            raw = rawTranscript,
                            apiKey = apiKey,
                            style = style,
                            language = language,
                            appName = appLabel,
                            beforeCursor = beforeCursor,
                            memoryContext = memoryCtx,
                            cancel = s.cancelHandle,
                        )
                    }.getOrNull()
                    if (cleaned != null) {
                        finalText = PersonalMemory.applyDeterministic(this, cleaned.text)
                        sourceLabel = "$sourceLabel + ${style.label}"
                    } else {
                        // LLM timed out or rate-limited: preserve Whisper's accurate text cleanly.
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
            report { it.copy(phase = idle, partial = "", statusHint = "", recordingStartedAt = null, levels = emptyList()) }
            return
        } catch (e: Throwable) {
            chunkFutures.forEach { it.cancel(true) }
            if (s.cancelled) {
                report { it.copy(phase = idle, partial = "", statusHint = "", recordingStartedAt = null, levels = emptyList()) }
                return
            }
            // Seamless automatic offline fallback on the EXACT recorded audio so zero words are lost!
            if (Engine.isModelInstalled(this) && allChunks.isNotEmpty()) {
                report { it.copy(statusHint = "Offline fallback…") }
                val fallback = runCatching { transcribeLocally(concat(allChunks), language) }.getOrNull()
                if (fallback != null) {
                    rawTranscript = fallback.first
                    finalText = fallback.second
                    sourceLabel = "Offline fallback · ${Engine.backend?.label ?: "Local"}"
                    shortSource = "Offline"
                } else {
                    cloudFailure = friendlyCloudError(e)
                }
            } else {
                cloudFailure = friendlyCloudError(e)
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
                    error = if (s.cancelled) null else problem,
                    lastSource = if (finalText.isNotBlank()) sourceLabel else it.lastSource,
                    lastRawText = if (finalText.isNotBlank()) rawTranscript else it.lastRawText,
                    lastLatencyMs = latency,
                    lastAudioMs = audioMs,
                )
            }
        }
    }

    /** Offline fallback helper that feeds an already-recorded PCM buffer into local Nemotron. */
    private fun transcribeLocally(samples: FloatArray, language: Language): Pair<String, String> {
        val t = Engine.transcriber(this)
        val english = Engine.backend != Backend.Npu || language == Language.English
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
        }
        val cleaned = PersonalMemory.applyDeterministic(this, Cleanup.tidy(raw, english))
        return raw to cleaned
    }

    // ---- Pure Offline Session (On-Device Nemotron + Cleanup + Personal Dictionary) ----

    private fun runOfflineSession(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        reader: Thread,
        appPackage: String?,
        onText: (String) -> Unit,
    ) {
        if (!Engine.isModelInstalled(this)) {
            s.cancelled = true
            s.recording = false
            reader.join(500)
            fail("Offline and no on-device voice model installed.")
            return
        }
        PersonalMemory.load(this)
        var transcriber: Transcriber? = null
        try {
            val t = Engine.transcriber(this).also { transcriber = it }
            val english = Engine.backend != Backend.Npu || Prefs.language(this) == Language.English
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
                report { it.copy(phase = idle, partial = "", statusHint = "", recordingStartedAt = null, levels = emptyList()) }
                return
            }
            report { it.copy(phase = Phase.Finishing, statusHint = "Finishing…") }
            val t0 = SystemClock.elapsedRealtime()
            val raw = t.finish()
            val text = PersonalMemory.applyDeterministic(this, Cleanup.tidy(raw, english))
            val latency = SystemClock.elapsedRealtime() - t0
            val problem = if (text.isBlank()) s.micError ?: "Didn't catch any words" else null
            val audioMs = samples * 1000 / SAMPLE_RATE
            val srcLabel = "Offline · ${Engine.backend?.label ?: "Local"}"
            main.post {
                if (text.isNotBlank() && !s.cancelled) {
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
        }
    }

    /** Records until the user stops, plus a short tail so the final syllable isn't clipped. */
    private fun record(s: Session, audio: AudioRecord, queue: LinkedBlockingQueue<FloatArray>) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = FloatArray(SAMPLE_RATE / 20) // 50 ms
        val levels = ArrayDeque<Float>()
        var stopAt = Long.MAX_VALUE
        try {
            audio.startRecording()
            if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                s.micError = "The microphone is busy or unavailable."
                return
            }
            while (!s.cancelled && SystemClock.elapsedRealtime() < stopAt) {
                if (!s.recording && stopAt == Long.MAX_VALUE) stopAt = SystemClock.elapsedRealtime() + TAIL_MS
                val n = audio.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n < 0) {
                    s.micError = "The microphone stopped working."
                    break
                }
                if (n == 0) continue
                val chunk = buf.copyOf(n)
                queue.put(chunk)
                levels.addLast(level(chunk))
                if (levels.size > LEVELS) levels.removeFirst()
                Murmur.update { it.copy(levels = levels.toList()) }
            }
            if (runCatching { audio.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)) {
                s.micError = "Another app is using the microphone."
            }
        } catch (e: Exception) {
            s.micError = "The microphone is busy or unavailable."
        } finally {
            runCatching { audio.stop() }
            audio.release()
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
            it.copy(phase = idle, partial = "", statusHint = "", recordingStartedAt = null, levels = emptyList(), error = message)
        }
    }

    private fun rms(chunk: FloatArray): Float {
        if (chunk.isEmpty()) return 0f
        var sum = 0.0
        for (s in chunk) sum += s * s
        return sqrt(sum / chunk.size).toFloat()
    }

    /** Loudness of a chunk mapped to 0..1: room noise stays near 0, normal speech drives bars vividly. */
    private fun level(chunk: FloatArray): Float {
        val db = 20 * log10(rms(chunk) + 1e-6)
        val x = ((db + 52) / 34).toFloat().coerceIn(0f, 1f)
        return x * sqrt(x)
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Murmur ready", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Murmur is ready to dictate"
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
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Murmur is ready")
            .setContentText("Tap the bubble above your keyboard to dictate")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Turn off", stop).build())
            .build()
    }
}

private val MULTI_SPACE = Regex("[ \\t]{2,}")
