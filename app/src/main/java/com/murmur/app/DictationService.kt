package com.murmur.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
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
import android.service.quicksettings.TileService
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

/** Shares the recording and transcription lifecycle between the activity and voice keyboard. */
class DictationService : Service() {

    companion object {
        private const val ACTION_STOP = "com.murmur.app.STOP"
        private const val CHANNEL = "murmur"
        private const val NOTIFICATION_ID = 1

        private const val TAIL_MS = 220L
        private const val AUTO_STOP_MS = 30_000L
        private const val MAX_AUDIO_SAMPLES = SAMPLE_RATE * 60 * 5

        private const val CHUNK_MIN_SAMPLES = SAMPLE_RATE * 18
        private const val CHUNK_MAX_SAMPLES = SAMPLE_RATE * 30
        private const val CHUNK_PAUSE_MS = 650L
        private const val CHUNK_DIP_MS = 250L
        private const val SILENCE_RMS = 0.008f
        private const val LEVELS = 48

        private val END = FloatArray(0)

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

        private fun failedWav(ctx: Context) = File(ctx.cacheDir, "last_failed.wav")
        private fun failedMeta(ctx: Context) = File(ctx.cacheDir, "last_failed.json")

        /** Restores pending-retry indicator on app start if a failed recording is cached. */
        fun refreshPendingRetry(ctx: Context) {
            val wav = failedWav(ctx)
            val meta = failedMeta(ctx)
            val ms = if (wav.exists() && meta.exists()) {
                runCatching { JSONObject(meta.readText()).optLong("audioMs", 0L).takeIf { it > 0L } }.getOrNull()
            } else null
            Murmur.update { it.copy(pendingRetryAudioMs = ms) }
        }

        fun dismissPendingRetry(ctx: Context) {
            runCatching { failedWav(ctx).delete() }
            runCatching { failedMeta(ctx).delete() }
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

                    if (provider.google && key.isNotBlank()) {
                        val options = Gemini.options(language, style != CleanupStyle.Exact,
                            PersonalMemory.snapshot.value.vocab.map { it.word })
                        val raw = Gemini.Session(key, options).transcribe(wavBytes)
                        finalText = PersonalMemory.applyDeterministic(appCtx, raw)
                        source = "Gemini"
                    } else if (provider == Provider.Groq && key.isNotBlank()) {
                        val audio = EncodedAudio(
                            bytes = wavBytes,
                            fileName = "retry.wav",
                            mimeType = "audio/wav",
                            durationMs = audioMs,
                            peakRms = 0.2f,
                        )
                        val stt = GroqClient.transcribeAudio(
                            audio = audio,
                            apiKey = key,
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
                                        apiKey = key,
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
                        }
                    } else if (Engine.isModelInstalled(appCtx)) {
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
                        }
                        finalText = PersonalMemory.applyDeterministic(appCtx, Cleanup.tidy(raw, english))
                        source = "Offline"
                    } else {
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

        private fun wavBytesToFloats(bytes: ByteArray): FloatArray {
            if (bytes.size <= 44) return FloatArray(0)
            val count = (bytes.size - 44) / 2
            val buf = ByteBuffer.wrap(bytes, 44, count * 2).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(count) { buf.short / 32768f }
        }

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

    private class Session {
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
        if (intent?.action == ACTION_STOP) {
            cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(NOTIFICATION_ID, notification())
        } catch (e: Exception) {
            Murmur.update { it.copy(phase = Phase.Off, error = "Couldn't start Murmur: ${e.message}") }
            notifyTile(this)
            stopSelf()
            return START_NOT_STICKY
        }

        netPool.execute {
            Prefs.warmCache(applicationContext)
            History.load(applicationContext)
            PersonalMemory.load(applicationContext)
            refreshPendingRetry(applicationContext)
            if (Prefs.provider(applicationContext).google) Gemini.warmUp()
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
            if (Prefs.provider(this) == Provider.Groq) netPool.execute { GroqClient.warmUp(Prefs.groqApiKey(this)) }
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
    fun listen(
        appPackage: String? = null,
        beforeCursor: String? = null,
        selectedText: String? = null,
        onText: (String) -> Unit,
    ): Boolean {
        if (destroyed || Murmur.state.value.phase != Phase.Ready) return false
        val s = Session().also { session = it }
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
        session?.recording = false
    }

    fun cancel() {
        session?.let {
            it.cancelled = true
            it.recording = false
            it.google?.cancel()
            it.cancelHandle.cancel()
        }
    }

    private fun runSession(
        s: Session,
        appPackage: String?,
        beforeCursor: String?,
        selectedText: String?,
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

        try {
            val useCloud = Prefs.useCloud(this) && isNetworkAvailable()
            if (selectedText != null && !useCloud) {
                cancel()
                fail("Voice editing needs a connection. Selection unchanged.")
            } else if (useCloud && Prefs.provider(this).google) {
                runGemini(s, queue, appPackage, selectedText, onText)
            } else if (useCloud) {
                runCloudSession(s, queue, reader, appPackage, beforeCursor, selectedText, onText)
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

    private fun runGemini(
        s: Session,
        queue: LinkedBlockingQueue<FloatArray>,
        appPackage: String?,
        selection: String?,
        onText: (String) -> Unit,
    ) {
        PersonalMemory.load(this)
        val provider = Prefs.provider(this)
        val language = Prefs.language(this)
        val options = Gemini.options(language, selection != null || Prefs.cleanupStyle(this) != CleanupStyle.Exact,
            PersonalMemory.snapshot.value.vocab.map { it.word }, selection)
        val google = Gemini.Session(Prefs.apiKey(this, provider), options)
        s.google = google
        if (s.cancelled) return resetToIdle()
        var stream = if (provider == Provider.Live && selection == null) google.stream { partial ->
            if (session === s && !s.cancelled) report { it.copy(partial = partial) }
        } else null
        val blocks = ArrayList<FloatArray>()
        var lastSpeech = SystemClock.elapsedRealtime()
        var count = 0L
        var source = "Gemini"
        var raw = ""
        var finalText = ""
        var error: String? = null
        var stopped = lastSpeech
        try {
            while (true) {
                val block = queue.take()
                if (block === END) break
                if (s.cancelled) continue
                blocks.add(block)
                count += block.size
                if (rms(block) >= SILENCE_RMS) lastSpeech = SystemClock.elapsedRealtime()
                if (SystemClock.elapsedRealtime() - lastSpeech >= AUTO_STOP_MS) s.recording = false
                if (stream?.send(block) == false) {
                    stream.close()
                    stream = null
                    report { it.copy(partial = "", statusHint = "Live unavailable · using Gemini") }
                }
            }
            if (s.cancelled) return resetToIdle()
            stopped = SystemClock.elapsedRealtime()
            report { it.copy(phase = Phase.Finishing, statusHint = "Transcribing…") }
            val prepared = AudioEncoder.trimAndNormalize(concat(blocks))
            if (s.micError != null || prepared.samples.isEmpty() || prepared.peakRms < 0.005f) {
                error = s.micError ?: "Didn't catch any words"
            } else {
                raw = stream?.finish().orEmpty()
                if (s.cancelled) return resetToIdle()
                if (raw.isBlank()) {
                    raw = google.transcribe(AudioEncoder.encodeWav(prepared.samples))
                } else source = "Gemini Live"
                if (selection != null) source = "Gemini Edit"
                finalText = PersonalMemory.applyDeterministic(this, raw)
            }
        } catch (e: Exception) {
            if (s.cancelled) return resetToIdle()
            if (selection == null && Engine.isModelInstalled(this)) {
                report { it.copy(statusHint = "Trying offline…") }
                runCatching { transcribeLocally(concat(blocks), language) }.onSuccess {
                    raw = it.first
                    finalText = it.second
                    source = "Offline"
                }
            }
            if (finalText.isBlank()) {
                error = (e as? Gemini.Failure)?.message ?: "Gemini couldn't transcribe. Check your connection."
                if (selection == null && !s.cancelled) saveFailedRecording(blocks, count * 1000 / SAMPLE_RATE, appPackage)
            }
        } finally {
            stream?.close()
        }
        val duration = count * 1000 / SAMPLE_RATE
        val latency = SystemClock.elapsedRealtime() - stopped
        main.post {
            if (s.cancelled) return@post resetToIdle()
            if (finalText.isNotBlank()) {
                History.add(this, finalText, duration, appPackage, source)
                onText(finalText)
            } else if (error == null) error = "Didn't catch any words"
            report {
                it.copy(phase = idle, partial = "", statusHint = "", levels = emptyList(),
                    recordingStartedAt = null, isVoiceEdit = false, error = error,
                    lastSource = if (finalText.isBlank()) it.lastSource else source,
                    lastRawText = raw, lastLatencyMs = latency, lastAudioMs = duration)
            }
        }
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
        report { it.copy(phase = Phase.Finishing, statusHint = if (isVoiceEdit) "Editing…" else "Transcribing…") }
        val t0 = SystemClock.elapsedRealtime()

        var finalText = ""
        var rawTranscript = ""
        var sourceLabel = "Cloud"
        var shortSource = if (isVoiceEdit) "Voice Edit" else "Cloud"
        var cloudFailure: String? = null

        try {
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
                        appName = appLabel,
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
            if (!isVoiceEdit && Engine.isModelInstalled(this) && allChunks.isNotEmpty()) {
                report { it.copy(statusHint = "Offline fallback…") }
                val fallback = runCatching { transcribeLocally(concat(allChunks), language) }.getOrNull()
                if (fallback != null) {
                    rawTranscript = fallback.first
                    finalText = fallback.second
                    sourceLabel = "Offline fallback · ${Engine.backend?.label ?: "Local"}"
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
        if (chunks.isEmpty() || audioMs < 500L) return
        val prepared = AudioEncoder.trimAndNormalize(concat(chunks))
        if (prepared.samples.size < SAMPLE_RATE / 2) return
        runCatching {
            val wav = AudioEncoder.encodeWav(prepared.samples)
            failedWav(this).writeBytes(wav)
            val meta = JSONObject()
                .put("audioMs", audioMs)
                .put("appPkg", appPackage ?: "")
                .toString()
            failedMeta(this).writeText(meta)
            report { it.copy(pendingRetryAudioMs = audioMs) }
        }
    }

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
                resetToIdle()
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
                        isVoiceEdit = false,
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
        var stopAt = Long.MAX_VALUE
        try {
            audio.startRecording()
            if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                s.micError = "The microphone is busy or unavailable."
                return
            }
            SnapMetrics.markMicStarted(SystemClock.uptimeMillis())
            while (!s.cancelled && SystemClock.elapsedRealtime() < stopAt) {
                if (!s.recording && stopAt == Long.MAX_VALUE) stopAt = SystemClock.elapsedRealtime() + TAIL_MS
                val n = audio.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n < 0) {
                    s.micError = "The microphone stopped working."
                    break
                }
                if (n == 0) continue
                val chunk = buf.copyOf(minOf(n, remaining))
                remaining -= chunk.size
                queue.put(chunk)
                if (remaining == 0) break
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
            .setContentText("Open Murmur or choose the Murmur Voice keyboard")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Turn off", stop).build())
            .build()
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>?) {
        writer.println("DictationService phase=${Murmur.state.value.phase}")
        writer.println(SnapMetrics.summary())
    }
}

private val MULTI_SPACE = Regex("[ \\t]{2,}")
