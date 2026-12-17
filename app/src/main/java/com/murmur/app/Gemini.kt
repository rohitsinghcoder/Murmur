package com.murmur.app

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

internal object Gemini {
    private const val HOST = "generativelanguage.googleapis.com"
    private const val MODELS = "https://$HOST/v1beta/models"
    private const val SOCKET = "wss://$HOST/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private const val MODEL = "gemini-transcribe-1"
    private const val LIVE = "gemini-transcribe-live-1"

    private const val CONNECT_TIMEOUT_MS = 5_000L
    private const val WRITE_TIMEOUT_MS = 10_000L
    private const val MAX_READ_TIMEOUT_MS = 25_000L
    private const val MAX_FALLBACK_READ_TIMEOUT_MS = 12_000L
    private const val WS_PING_INTERVAL_SEC = 20L
    private const val WARMUP_COOLDOWN_MS = 45_000L
    private const val WARMUP_TIMEOUT_MS = 2_500L
    internal const val DEFAULT_SETUP_TIMEOUT_MS = 3_000L
    internal const val LIVE_CHUNK_SAMPLES = SAMPLE_RATE * 160 / 1000
    private const val MAX_FRAME_SAMPLES = SAMPLE_RATE
    private const val MAX_PENDING_SETUP_SAMPLES = SAMPLE_RATE * 4
    @Volatile private var lastWarmupNs = 0L

    // Numeric-only failure codes for SnapTrace diagnostics (no PII or raw payloads).
    const val ERR_LIVE_NOT_READY = 10
    const val ERR_LIVE_SETUP_TIMEOUT = 11
    const val ERR_LIVE_FINISH_TIMEOUT = 12
    const val ERR_LIVE_PREMATURE_TURN = 13
    const val ERR_LIVE_SERVER_ERROR = 14
    const val ERR_LIVE_GO_AWAY = 15
    const val ERR_LIVE_SOCKET_FAILURE = 16
    const val ERR_LIVE_SOCKET_CLOSED = 17
    const val ERR_LIVE_EMPTY_RESULT = 18
    const val ERR_LIVE_SEND_FAILED = 19
    const val ERR_BATCH_INCOMPLETE = 20
    const val ERR_BATCH_IO = 21
    const val ERR_BATCH_EMPTY = 22
    const val ERR_LIVE_NO_SPEECH = 23
    const val ERR_LIVE_SHORT_TIMEOUT = 24

    // Only abandon a short, stalled turn early. Preserve the normal budget once text arrives.
    internal fun shortRetryMs(audioMs: Long): Long? =
        if (audioMs in 1L until 4_000L) 1_500L else null

    internal fun batchTimeoutMs(audioMs: Long, fallbackWithGroq: Boolean = false): Long {
        val cap = if (fallbackWithGroq) MAX_FALLBACK_READ_TIMEOUT_MS else MAX_READ_TIMEOUT_MS
        return (8_000L + audioMs.coerceAtLeast(0L) / 4L).coerceIn(8_000L, cap)
    }

    internal fun liveFinishTimeoutMs(audioMs: Long): Long =
        (3_000L + audioMs.coerceAtLeast(0L) / 15L).coerceIn(3_000L, 6_000L)

    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(MAX_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .pingInterval(WS_PING_INTERVAL_SEC, TimeUnit.SECONDS)
            .build()
    }

    /** Pre-initializes the local HTTP client off the UI thread without sending network traffic. */
    fun warmUp() {
        client
    }

    /**
     * Best-effort DNS + TCP + TLS 1.3 pre-warm against the Gemini host with a 45 s cooldown.
     * Sends an unauthenticated HEAD request (zero API key, audio, or user text) so the first
     * dictation after idle can resume the cached TLS session immediately.
     */
    fun warmUpNetwork(
        callFactory: Call.Factory = client,
        url: String = "https://$HOST/",
        nowNs: () -> Long = System::nanoTime,
        cooldownMs: Long = WARMUP_COOLDOWN_MS,
    ): Boolean {
        val now = nowNs()
        val prev = lastWarmupNs
        if (prev != 0L && (now - prev) / 1_000_000L < cooldownMs) return false
        lastWarmupNs = now
        return runCatching {
            val task = callFactory.newCall(Request.Builder().url(url).head().build())
            if (task.timeout() !== okio.Timeout.NONE) {
                task.timeout().timeout(WARMUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            task.execute().use { /* Connection and TLS session are now warm. */ }
            true
        }.getOrDefault(false)
    }

    internal fun resetWarmupForTest() {
        lastWarmupNs = 0L
    }

    class Failure(val status: Int) : IOException(when (status) {
        400, 401, 403 -> "Google rejected the request. Check your key and model access."
        429 -> "Gemini quota reached. Retry later or switch to Offline."
        else -> "Gemini unavailable (HTTP $status). Try again later."
    })

    fun options(language: Language, smart: Boolean, terms: List<String>, selection: String? = null) =
        JSONObject().apply {
            put("mode", if (smart) "SMART" else "VERBATIM")
            if (language != Language.Auto) put("languageCodes", JSONArray(listOf(language.code + "-IN")))
            if (terms.isNotEmpty()) put("customVocabulary", JSONArray(terms.take(1000)))
            if (smart && !selection.isNullOrBlank()) put("sourceText", selection)
        }

    private fun request(url: String, key: String) =
        Request.Builder().url(url).header("x-goog-api-key", key)

    private fun response(call: Call): JSONObject = call.execute().use {
        if (!it.isSuccessful) throw Failure(it.code)
        JSONObject(it.body!!.string())
    }

    fun test(
        key: String,
        live: Boolean,
        callFactory: Call.Factory = client,
        baseUrl: String = MODELS,
    ) {
        val data = response(callFactory.newCall(request("$baseUrl?pageSize=1000", key).build()))
        val models = data.getJSONArray("models")
        val names = (0 until models.length()).map { models.getJSONObject(it).getString("name") }
        check("models/$MODEL" in names && (!live || "models/$LIVE" in names)) {
            "This project doesn't have access to the selected model."
        }
    }

    fun parse(data: JSONObject): String {
        val candidates = data.optJSONArray("candidates") ?: return ""
        if (candidates.length() == 0) return ""
        val result = candidates.getJSONObject(0)
        check(result.optString("finishReason") == "STOP") { "Incomplete transcript" }
        val parts = result.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        return buildString {
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (!part.optBoolean("thought")) append(part.optString("text"))
            }
        }.trim().takeUnless(Cleanup::isMissingInputReply).orEmpty()
    }

    class Session(
        private val key: String,
        private val options: JSONObject,
        private val callFactory: Call.Factory = client,
        private val socketFactory: WebSocket.Factory = client,
        private val baseUrl: String = MODELS,
        private val socketUrl: String = SOCKET,
    ) {
        @Volatile private var call: Call? = null
        @Volatile private var live: Stream? = null
        @Volatile private var cancelled = false

        fun cancel() {
            cancelled = true
            call?.cancel()
            live?.close()
        }

        fun stream(
            setupTimeoutMs: Long = DEFAULT_SETUP_TIMEOUT_MS,
            finishTimeoutMs: Long? = null,
            chunkSamples: Int = LIVE_CHUNK_SAMPLES,
            nowNs: () -> Long = System::nanoTime,
            partial: (String) -> Unit,
        ): Stream =
            Stream(
                key = key,
                options = options,
                partial = partial,
                socketFactory = socketFactory,
                socketUrl = socketUrl,
                setupTimeoutMs = setupTimeoutMs,
                finishTimeoutMs = finishTimeoutMs,
                chunkSamples = chunkSamples,
                nowNs = nowNs,
            ).also {
                live = it
                if (cancelled) it.close()
            }

        fun transcribe(
            audioBytes: ByteArray,
            mimeType: String = "audio/wav",
            audioMs: Long = 0L,
            timeoutMs: Long = batchTimeoutMs(audioMs),
        ): String {
            if (cancelled) throw IOException("Cancelled")
            val audio = JSONObject().put("mimeType", mimeType)
                .put("data", Base64.getEncoder().encodeToString(audioBytes))
            val content = JSONObject().put("parts", JSONArray().put(JSONObject().put("inlineData", audio)))
            val body = JSONObject().put("contents", JSONArray().put(content))
                .put("generationConfig", JSONObject().put("audioTranscriptionConfig", options))
                .toString().toRequestBody("application/json".toMediaType())
            val task = callFactory.newCall(request("$baseUrl/$MODEL:generateContent", key).post(body).build())
            if (task.timeout() !== okio.Timeout.NONE) {
                task.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            }
            call = task
            if (cancelled) task.cancel()
            return parse(response(task))
        }
    }

    /** Smart final segments are cumulative revisions. Verbatim segments are incremental.
     * https://aistudio.google.com/docs/live-api/live-transcribe#interim-transcriptions */
    internal class LiveText(private val smart: Boolean) {
        private val committed = StringBuilder()
        fun accept(content: JSONObject) {
            val segment = content.optJSONObject("inputTranscription")?.optString("text") ?: return
            if (segment.isEmpty()) return
            if (smart) committed.clear()
            committed.append(segment)
        }
        fun text() = committed.toString().trim()
    }

    // One manual turn. Buffers early PCM while the socket sets up and batches ~160 ms frames
    // so the mic consumer never blocks and trailing syllables always flush before activityEnd.
    class Stream(
        key: String,
        options: JSONObject,
        private val partial: (String) -> Unit,
        socketFactory: WebSocket.Factory = client,
        socketUrl: String = SOCKET,
        private val setupTimeoutMs: Long = DEFAULT_SETUP_TIMEOUT_MS,
        private val finishTimeoutMs: Long? = null,
        private val chunkSamples: Int = LIVE_CHUNK_SAMPLES,
        private val nowNs: () -> Long = System::nanoTime,
    ) : WebSocketListener() {
        private val stateLock = Any()
        private val createdNs = nowNs()
        private val ready = CompletableFuture<Unit>()
        private val result = CompletableFuture<String>()
        private val transcript = LiveText(options.optString("mode") == "SMART")
        private val pendingChunks = ArrayList<FloatArray>()
        private var pendingSampleCount = 0
        private var socketReady = false
        @Volatile private var ended = false
        private var endInputNs = 0L
        @Volatile var hasPartial = false
            private set
        @Volatile var failCode: Int = 0
            private set

        private val setup = JSONObject().put("model", "models/$LIVE")
            .put("generationConfig", JSONObject("""{"responseModalities":["TEXT"]}"""))
            .put("realtimeInputConfig", JSONObject("""{"automaticActivityDetection":{"disabled":true}}"""))
            .put("inputAudioTranscription", options)
        private val socket = socketFactory.newWebSocket(request(socketUrl, key).build(), this)

        private fun recordFailLocked(code: Int) {
            if (code != 0 && failCode == 0) failCode = code
        }

        private fun sendPcmFrameLocked(webSocket: WebSocket, samples: FloatArray, start: Int, count: Int): Boolean {
            val pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in start until start + count) {
                pcm.putShort((samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
            }
            val audio = JSONObject().put("mimeType", "audio/pcm;rate=16000")
                .put("data", Base64.getEncoder().encodeToString(pcm.array()))
            return webSocket.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
        }

        private fun flushPendingLocked(webSocket: WebSocket): Boolean {
            if (pendingSampleCount == 0) return true
            val combined = if (pendingChunks.size == 1) {
                pendingChunks[0]
            } else {
                FloatArray(pendingSampleCount).also { out ->
                    var at = 0
                    for (c in pendingChunks) {
                        c.copyInto(out, at)
                        at += c.size
                    }
                }
            }
            pendingChunks.clear()
            pendingSampleCount = 0
            var offset = 0
            while (offset < combined.size) {
                val len = minOf(MAX_FRAME_SAMPLES, combined.size - offset)
                if (!sendPcmFrameLocked(webSocket, combined, offset, len)) {
                    closeLocked(ERR_LIVE_SEND_FAILED)
                    return false
                }
                offset += len
            }
            return true
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(stateLock) {
                if (result.isDone) {
                    webSocket.cancel()
                    return
                }
                if (!webSocket.send(JSONObject().put("setup", setup).toString())) {
                    closeLocked(ERR_LIVE_SEND_FAILED)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (result.isDone) return
            runCatching {
                val msg = JSONObject(text)
                if (msg.has("error")) {
                    val code = msg.optJSONObject("error")?.optInt("code", 0) ?: 0
                    return close(if (code in 400..599) code else ERR_LIVE_SERVER_ERROR)
                }
                if (msg.has("goAway")) return close(ERR_LIVE_GO_AWAY)
                if (msg.has("setupComplete")) {
                    synchronized(stateLock) {
                        if (result.isDone) return
                        if (!webSocket.send("""{"realtimeInput":{"activityStart":{}}}""")) {
                            closeLocked(ERR_LIVE_SEND_FAILED)
                            return
                        }
                        socketReady = true
                        ready.complete(Unit)
                        if (!flushPendingLocked(webSocket)) return
                    }
                }
                val content = msg.optJSONObject("serverContent") ?: return
                var emitPartial: String? = null
                synchronized(stateLock) {
                    if (result.isDone) return
                    if (content.has("inputTranscription")) {
                        transcript.accept(content)
                        if (!ended) {
                            val preview = transcript.text().takeUnless(Cleanup::isMissingInputReply).orEmpty()
                            hasPartial = preview.isNotBlank()
                            emitPartial = preview
                        }
                    }
                    val turnDone = content.optBoolean("turnComplete")
                    val genDone = content.optBoolean("generationComplete")
                    if (turnDone && !ended) {
                        recordFailLocked(ERR_LIVE_PREMATURE_TURN)
                        result.complete("")
                    } else if (ended && (turnDone || genDone)) {
                        val finalText = transcript.text()
                        when {
                            Cleanup.isMissingInputReply(finalText) -> {
                                recordFailLocked(ERR_LIVE_NO_SPEECH)
                                result.complete("")
                            }
                            finalText.isNotEmpty() -> result.complete(finalText)
                            turnDone -> {
                                recordFailLocked(ERR_LIVE_EMPTY_RESULT)
                                result.complete("")
                            }
                        }
                    }
                }
                emitPartial?.let(partial)
            }.onFailure { close(ERR_LIVE_SOCKET_FAILURE) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            close(response?.code?.takeIf { it in 400..599 } ?: ERR_LIVE_SOCKET_FAILURE)

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) =
            close(if (code in 1000..4999) code else ERR_LIVE_SOCKET_CLOSED)

        fun send(samples: FloatArray): Boolean {
            if (samples.isEmpty()) return !result.isDone
            synchronized(stateLock) {
                if (result.isDone || ended) return false
                if (!socketReady) {
                    val elapsedMs = (nowNs() - createdNs) / 1_000_000L
                    if (elapsedMs >= setupTimeoutMs || pendingSampleCount + samples.size > MAX_PENDING_SETUP_SAMPLES) {
                        closeLocked(ERR_LIVE_SETUP_TIMEOUT)
                        return false
                    }
                    pendingChunks.add(samples)
                    pendingSampleCount += samples.size
                    return true
                }
                pendingChunks.add(samples)
                pendingSampleCount += samples.size
                return if (pendingSampleCount >= chunkSamples) flushPendingLocked(socket) else true
            }
        }

        // Called by the same queue consumer as send(), always after the last PCM frame.
        fun endInput(): Boolean {
            synchronized(stateLock) {
                if (ended || result.isDone) return ended
                if (!socketReady) {
                    closeLocked(ERR_LIVE_NOT_READY)
                    return false
                }
                if (!flushPendingLocked(socket)) return false
                endInputNs = nowNs()
                ended = true
                if (!socket.send("""{"realtimeInput":{"activityEnd":{}}}""")) {
                    closeLocked(ERR_LIVE_SEND_FAILED)
                    return false
                }
                return true
            }
        }

        private fun awaitResult(startNs: Long, timeoutMs: Long): String? {
            val left = TimeUnit.MILLISECONDS.toNanos(timeoutMs) - (nowNs() - startNs)
            return try {
                result.get(left.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                null
            }
        }

        fun finish(audioMs: Long = 0L): String {
            if (!endInput() && !result.isDone) return ""
            val startedNs = nowNs()
            val retryMs = if (finishTimeoutMs == null && !hasPartial) shortRetryMs(audioMs) else null
            try {
                if (retryMs != null) {
                    // Mic release overlaps the Live wait. Count from activityEnd, not finish().
                    awaitResult(endInputNs, retryMs)?.let { return it }
                    synchronized(stateLock) {
                        if (result.isDone) return result.getNow("")
                        // A late segment can arrive after the preview UI has stopped updating.
                        val text = transcript.text()
                        when {
                            text.isBlank() -> closeLocked(ERR_LIVE_SHORT_TIMEOUT)
                            Cleanup.isMissingInputReply(text) -> closeLocked(ERR_LIVE_NO_SPEECH)
                            else -> Unit // Let the recognizer finish its revision.
                        }
                        if (result.isDone) return result.getNow("")
                    }
                }
                awaitResult(startedNs, finishTimeoutMs ?: liveFinishTimeoutMs(audioMs))?.let { return it }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return synchronized(stateLock) {
                if (!result.isDone) closeLocked(ERR_LIVE_FINISH_TIMEOUT)
                result.getNow("")
            }
        }

        fun close(code: Int = 0) {
            synchronized(stateLock) { closeLocked(code) }
        }

        private fun closeLocked(code: Int) {
            recordFailLocked(code)
            pendingChunks.clear()
            pendingSampleCount = 0
            result.complete("")
            ready.complete(Unit)
            socket.cancel()
        }
    }
}
