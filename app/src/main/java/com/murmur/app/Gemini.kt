package com.murmur.app

import java.io.IOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/**
 * Returns the JSON string value for [key], or null if the key is absent, JSON null
 * ([JSONObject.NULL], which Android's `optString` turns into the literal `"null"`), or non-String.
 */
internal fun JSONObject.optStringOrNull(key: String): String? {
    if (isNull(key)) return null
    return opt(key) as? String
}

internal object Gemini {
    private const val HOST = "generativelanguage.googleapis.com"
    private const val MODELS = "https://$HOST/v1beta/models"
    private const val SOCKET = "wss://$HOST/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private const val MODEL = "gemini-transcribe-1"
    private const val LIVE = "gemini-transcribe-live-1"

    private const val CONNECT_TIMEOUT_MS = 3_000L
    private const val WRITE_TIMEOUT_MS = 10_000L
    private const val MAX_READ_TIMEOUT_MS = 25_000L
    private const val MAX_FALLBACK_READ_TIMEOUT_MS = 12_000L
    private const val WS_PING_INTERVAL_SEC = 20L
    private const val WARMUP_COOLDOWN_MS = 45_000L
    private const val REPLENISH_COOLDOWN_MS = 3_000L
    private const val WARMUP_TIMEOUT_MS = 2_500L
    internal const val MAX_SOURCE_TEXT_BYTES = 65_536
    internal const val DEFAULT_SETUP_TIMEOUT_MS = 3_000L
    // 100 ms chunks (Google's recommended cadence for gemini-transcribe-live-1; exact 5 x 20 ms reads).
    internal const val LIVE_CHUNK_SAMPLES = SAMPLE_RATE * 100 / 1000
    private const val MAX_FRAME_SAMPLES = SAMPLE_RATE
    private const val MAX_PENDING_SETUP_SAMPLES = SAMPLE_RATE * 4
    private const val AUDIO_FRAME_PREFIX = """{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":""""
    private const val AUDIO_FRAME_SUFFIX = """"}}}"""
    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private val B64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()

    private val lastWarmupNs = AtomicLong(0L)
    private val warmingInFlight = AtomicBoolean(false)
    // Set when a Live WebSocket upgrades and consumes the pooled HTTP/1.1 TLS socket; cleared when
    // warmUpNetwork(forLiveWebSocket = true) replenishes a fresh idle HTTP/1.1 socket.
    internal val http1SocketConsumed = AtomicBoolean(false)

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

    /**
     * Interim-aware stall retry budget for Live finish:
     * - No partial & no interim: 1500 ms (<4 s) or 2200 ms (>=4 s)
     * - Interim received without final partial: 2400 ms (<4 s) or null (>=4 s, full budget)
     * - Final partial received: null (preserve full finish budget for final revision)
     */
    internal fun stallRetryMs(audioMs: Long, hasPartial: Boolean, hasInterim: Boolean): Long? {
        if (audioMs <= 0L || hasPartial) return null
        return when {
            !hasInterim -> if (audioMs < 4_000L) 1_500L else 2_200L
            audioMs < 4_000L -> 2_400L
            else -> null
        }
    }

    /** Zero-copy pure-Kotlin RFC 4648 Base64 appender directly into [dst] (zero intermediate ByteArray/String). */
    internal fun appendBase64(dst: StringBuilder, src: ByteArray, length: Int = src.size) {
        if (length <= 0) return
        val encodedLen = ((length + 2) / 3) * 4
        dst.ensureCapacity(dst.length + encodedLen)
        var i = 0
        val fullGroups = length - (length % 3)
        while (i < fullGroups) {
            val b0 = src[i].toInt() and 0xFF
            val b1 = src[i + 1].toInt() and 0xFF
            val b2 = src[i + 2].toInt() and 0xFF
            val v = (b0 shl 16) or (b1 shl 8) or b2
            dst.append(B64_ALPHABET[(v ushr 18) and 0x3F])
            dst.append(B64_ALPHABET[(v ushr 12) and 0x3F])
            dst.append(B64_ALPHABET[(v ushr 6) and 0x3F])
            dst.append(B64_ALPHABET[v and 0x3F])
            i += 3
        }
        val rem = length - i
        if (rem == 1) {
            val b0 = src[i].toInt() and 0xFF
            dst.append(B64_ALPHABET[b0 ushr 2])
            dst.append(B64_ALPHABET[(b0 shl 4) and 0x3F])
            dst.append('=')
            dst.append('=')
        } else if (rem == 2) {
            val b0 = src[i].toInt() and 0xFF
            val b1 = src[i + 1].toInt() and 0xFF
            val v = (b0 shl 8) or b1
            dst.append(B64_ALPHABET[(v ushr 10) and 0x3F])
            dst.append(B64_ALPHABET[(v ushr 4) and 0x3F])
            dst.append(B64_ALPHABET[(v shl 2) and 0x3F])
            dst.append('=')
        }
    }

    internal fun batchTimeoutMs(audioMs: Long, fallbackWithGroq: Boolean = false): Long {
        val cap = if (fallbackWithGroq) MAX_FALLBACK_READ_TIMEOUT_MS else MAX_READ_TIMEOUT_MS
        return (8_000L + audioMs.coerceAtLeast(0L) / 4L).coerceIn(8_000L, cap)
    }

    internal fun liveFinishTimeoutMs(audioMs: Long): Long =
        (3_000L + audioMs.coerceAtLeast(0L) / 15L).coerceIn(3_000L, 6_000L)

    internal val client by lazy {
        HttpCore.baseClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(MAX_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .pingInterval(WS_PING_INTERVAL_SEC, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Derived HTTP/1.1 client sharing [HttpCore.connectionPool], [CachedDns], and SSLContext so
     * Live WebSocket warm-ups match OkHttp 4.12's `[HTTP_1_1]` WebSocket Address.protocols.
     */
    internal val http1WarmupClient by lazy {
        client.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    /** Pre-initializes the local HTTP client off the UI thread without sending network traffic. */
    fun warmUp() {
        client
    }

    /**
     * Best-effort DNS + TCP + TLS 1.3 pre-warm against the Gemini host with a 45 s cooldown.
     * Sends an unauthenticated HEAD request (zero API key, audio, or user text). When a Live
     * WebSocket has consumed the pooled HTTP/1.1 socket ([http1SocketConsumed]), replenishment
     * bypasses the 45 s cooldown with a 3 s floor so back-to-back Live dictations save 120-280 ms.
     */
    fun warmUpNetwork(
        callFactory: Call.Factory = client,
        url: String = "https://$HOST/",
        nowNs: () -> Long = System::nanoTime,
        cooldownMs: Long = WARMUP_COOLDOWN_MS,
        forLiveWebSocket: Boolean = false,
    ): Boolean {
        val now = nowNs()
        val prev = lastWarmupNs.get()
        val effectiveCooldownMs = if (forLiveWebSocket && http1SocketConsumed.get()) {
            minOf(cooldownMs, REPLENISH_COOLDOWN_MS)
        } else {
            cooldownMs
        }
        if (prev != 0L && (now - prev) / 1_000_000L < effectiveCooldownMs) return false
        if (!warmingInFlight.compareAndSet(false, true)) return false
        return try {
            val effectiveFactory = if (forLiveWebSocket && callFactory === client) http1WarmupClient else callFactory
            val ok = runCatching {
                val task = effectiveFactory.newCall(Request.Builder().url(url).head().build())
                if (task.timeout() !== okio.Timeout.NONE) {
                    task.timeout().timeout(WARMUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                task.execute().use { /* Connection and TLS session are now warm. */ }
                true
            }.getOrDefault(false)
            if (ok) {
                lastWarmupNs.set(nowNs())
                if (forLiveWebSocket) http1SocketConsumed.set(false)
            } else {
                CachedDns.invalidate(HOST)
            }
            ok
        } finally {
            warmingInFlight.set(false)
        }
    }

    internal fun resetWarmupForTest() {
        lastWarmupNs.set(0L)
        warmingInFlight.set(false)
        http1SocketConsumed.set(false)
    }

    class Failure(val status: Int) : IOException(when (status) {
        400, 401, 403 -> "Google rejected the request. Check your key and model access."
        429 -> "Gemini quota reached. Retry later or switch to Offline."
        else -> "Gemini unavailable (HTTP $status). Try again later."
    })

    internal fun isOversizedSourceText(selection: String?): Boolean {
        if (selection.isNullOrBlank()) return false
        if (selection.length * 3 <= MAX_SOURCE_TEXT_BYTES) return false
        if (selection.length > MAX_SOURCE_TEXT_BYTES) return true
        return selection.toByteArray(Charsets.UTF_8).size > MAX_SOURCE_TEXT_BYTES
    }

    fun options(language: Language, smart: Boolean, terms: List<String>, selection: String? = null) =
        JSONObject().apply {
            put("mode", if (smart) "SMART" else "VERBATIM")
            if (language != Language.Auto) put("languageCodes", JSONArray(listOf(language.code + "-IN")))
            if (terms.isNotEmpty()) put("customVocabulary", JSONArray(terms.take(1000)))
            if (smart && !selection.isNullOrBlank()) {
                check(!isOversizedSourceText(selection)) {
                    "Selection is too long to edit. Selection unchanged."
                }
                put("sourceText", selection)
            }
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
        val result = candidates.optJSONObject(0) ?: throw IllegalStateException("Invalid transcript payload")
        check(result.optStringOrNull("finishReason") == "STOP") { "Incomplete transcript" }
        val parts = result.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        return buildString {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: throw IllegalStateException("Invalid transcript payload")
                if (part.optBoolean("thought")) continue
                val textField = if (part.has("text")) {
                    part.optStringOrNull("text") ?: throw IllegalStateException("Invalid transcript payload")
                } else null
                val chunk = when {
                    !textField.isNullOrEmpty() -> textField
                    part.has("audioTranscription") -> {
                        val at = part.optJSONObject("audioTranscription")
                            ?: throw IllegalStateException("Invalid transcript payload")
                        if (at.has("text")) {
                            at.optStringOrNull("text") ?: throw IllegalStateException("Invalid transcript payload")
                        } else ""
                    }
                    else -> ""
                }
                if (chunk.isNotEmpty()) append(chunk)
            }
        }.trim().takeUnless(Cleanup::isMissingInputReply).orEmpty()
    }

    /**
     * Streaming JSON RequestBody for batch `:generateContent` that writes Base64 directly in
     * 24 KiB chunks to the socket sink — cuts peak heap from ~4-16 MB down to ~64 KB and avoids
     * AOSP JSONObject's char-by-char `\/` escaping on Base64 strings.
     */
    private class StreamingAudioRequestBody(
        private val audioBytes: ByteArray,
        mimeType: String,
        options: JSONObject,
    ) : RequestBody() {
        private val prefix =
            """{"contents":[{"parts":[{"inlineData":{"mimeType":${JSONObject.quote(mimeType)},"data":""""
                .toByteArray(Charsets.UTF_8)
        private val suffix =
            """"}}]}],"generationConfig":{"audioTranscriptionConfig":$options}}"""
                .toByteArray(Charsets.UTF_8)

        override fun contentType(): MediaType = JSON_MEDIA_TYPE

        override fun contentLength(): Long {
            val b64Len = ((audioBytes.size + 2L) / 3L) * 4L
            return prefix.size + b64Len + suffix.size
        }

        override fun writeTo(sink: BufferedSink) {
            sink.write(prefix)
            val encoder = Base64.getEncoder()
            // Chunk size must be a multiple of 3 so intermediate blocks emit zero '=' padding.
            val chunkRaw = 24 * 1024
            var offset = 0
            val total = audioBytes.size
            val rawSlice = ByteArray(minOf(chunkRaw, total))
            while (offset < total) {
                val len = minOf(chunkRaw, total - offset)
                val encoded = if (offset == 0 && len == total) {
                    encoder.encode(audioBytes)
                } else if (len == rawSlice.size) {
                    System.arraycopy(audioBytes, offset, rawSlice, 0, len)
                    encoder.encode(rawSlice)
                } else {
                    encoder.encode(audioBytes.copyOfRange(offset, offset + len))
                }
                sink.write(encoded)
                offset += len
            }
            sink.write(suffix)
        }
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
            onEndSent: () -> Unit = {},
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
                onEndSent = onEndSent,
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
            check(!isOversizedSourceText(options.optStringOrNull("sourceText"))) {
                "Selection is too long to edit. Selection unchanged."
            }
            val body = StreamingAudioRequestBody(audioBytes, mimeType, options)
            val task = callFactory.newCall(request("$baseUrl/$MODEL:generateContent", key).post(body).build())
            if (task.timeout() !== okio.Timeout.NONE) {
                task.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            }
            call = task
            if (cancelled) task.cancel()
            return try {
                parse(response(task))
            } catch (e: IOException) {
                if (e !is Failure) CachedDns.invalidate(HOST)
                throw e
            }
        }
    }

    /** Smart final segments are cumulative revisions. Verbatim segments are incremental.
     * https://aistudio.google.com/docs/live-api/live-transcribe#interim-transcriptions */
    internal class LiveText(private val smart: Boolean) {
        private val committed = StringBuilder()
        fun accept(content: JSONObject): Boolean {
            val input = content.optJSONObject("inputTranscription") ?: return false
            val segment = input.optStringOrNull("text").orEmpty()
            if (segment.isEmpty() && !smart) return false
            if (smart) committed.clear()
            committed.append(segment)
            return true
        }
        fun text() = committed.toString().trim()
    }

    // One manual turn. Buffers early PCM while the socket sets up and batches ~100 ms frames
    // with zero intermediate FloatArray/ByteBuffer/JSONObject allocations.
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
        private val onEndSent: () -> Unit = {},
    ) : WebSocketListener() {
        private val stateLock = Any()
        private val createdNs = nowNs()
        private val ready = CompletableFuture<Unit>()
        private val result = CompletableFuture<String>()
        private val smartMode = options.optStringOrNull("mode") == "SMART"
        private val replenishOnComplete = socketFactory === client
        private val transcript = LiveText(smartMode)
        private val pendingChunks = ArrayList<FloatArray>(8)
        private var pendingSampleCount = 0
        private var socketReady = false
        private var endRequested = false
        private var completedNormally = false
        private var smartCleared = false
        @Volatile private var ended = false
        private var endInputNs = 0L
        @Volatile var hasPartial = false
            private set
        @Volatile var hasInterim = false
            private set
        @Volatile var failCode: Int = 0
            private set

        // Reusable PCM + JSON frame scratch buffers (used exclusively under stateLock).
        private var pcmScratch = ByteArray(chunkSamples.coerceAtLeast(1600) * 2)
        private val frameSb = StringBuilder(AUDIO_FRAME_PREFIX.length + chunkSamples * 3 + AUDIO_FRAME_SUFFIX.length)

        private val setup = JSONObject().put("model", "models/$LIVE")
            .put("generationConfig", JSONObject("""{"responseModalities":["TEXT"]}"""))
            .put("realtimeInputConfig", JSONObject("""{"automaticActivityDetection":{"disabled":true}}"""))
            .put("inputAudioTranscription", options)

        // Nullable to guard against synchronous onFailure callback during constructor execution.
        @Volatile private var socket: WebSocket? = null

        init {
            socket = socketFactory.newWebSocket(request(socketUrl, key).build(), this)
        }

        private fun recordFailLocked(code: Int) {
            if (code != 0 && failCode == 0) failCode = code
        }

        /** Encodes [byteCount] LE PCM bytes in [pcmScratch] directly into [frameSb] (zero intermediate copies). */
        private fun sendScratchFrameLocked(webSocket: WebSocket, byteCount: Int): Boolean {
            frameSb.setLength(0)
            frameSb.append(AUDIO_FRAME_PREFIX)
            appendBase64(frameSb, pcmScratch, byteCount)
            frameSb.append(AUDIO_FRAME_SUFFIX)
            return webSocket.send(frameSb.toString())
        }

        private fun flushPendingLocked(webSocket: WebSocket): Boolean {
            if (pendingSampleCount == 0) return true
            val totalSamples = pendingSampleCount
            val neededBytes = minOf(totalSamples, MAX_FRAME_SAMPLES) * 2
            if (pcmScratch.size < neededBytes) pcmScratch = ByteArray(neededBytes)

            var dst = 0
            var chunkIdx = 0
            while (chunkIdx < pendingChunks.size) {
                val c = pendingChunks[chunkIdx]
                var i = 0
                val n = c.size
                while (i < n) {
                    val s = c[i]
                    val clamped = when {
                        s > 1f -> 1f
                        s < -1f -> -1f
                        else -> s
                    }
                    val v = (clamped * 32767f).toInt()
                    pcmScratch[dst] = (v and 0xFF).toByte()
                    pcmScratch[dst + 1] = ((v ushr 8) and 0xFF).toByte()
                    dst += 2
                    i++
                    if (dst == MAX_FRAME_SAMPLES * 2) {
                        if (!sendScratchFrameLocked(webSocket, dst)) {
                            pendingChunks.clear()
                            pendingSampleCount = 0
                            closeLocked(ERR_LIVE_SEND_FAILED)
                            return false
                        }
                        dst = 0
                    }
                }
                chunkIdx++
            }
            pendingChunks.clear()
            pendingSampleCount = 0
            if (dst > 0 && !sendScratchFrameLocked(webSocket, dst)) {
                closeLocked(ERR_LIVE_SEND_FAILED)
                return false
            }
            return true
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            // Upgrading to WebSocket permanently consumes the pooled HTTP/1.1 TLS socket.
            http1SocketConsumed.set(true)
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
                    var invokeEndSent = false
                    synchronized(stateLock) {
                        if (result.isDone) return
                        if (!webSocket.send("""{"realtimeInput":{"activityStart":{}}}""")) {
                            closeLocked(ERR_LIVE_SEND_FAILED)
                            return
                        }
                        socketReady = true
                        if (!flushPendingLocked(webSocket)) {
                            ready.complete(Unit)
                            return
                        }
                        if (endRequested && !ended) {
                            if (!webSocket.send("""{"realtimeInput":{"activityEnd":{}}}""")) {
                                closeLocked(ERR_LIVE_SEND_FAILED)
                                return
                            }
                            endInputNs = nowNs()
                            ended = true
                            invokeEndSent = true
                        }
                        ready.complete(Unit)
                    }
                    if (invokeEndSent) onEndSent()
                }
                val content = msg.optJSONObject("serverContent") ?: return
                var emitPartial: String? = null
                var shouldReplenish = false
                synchronized(stateLock) {
                    if (result.isDone) return
                    val hasFinalSeg = content.has("inputTranscription")
                    if (hasFinalSeg) {
                        val accepted = transcript.accept(content)
                        if (accepted && smartMode) smartCleared = transcript.text().isBlank()
                        if (accepted) {
                            val preview = transcript.text().takeUnless(Cleanup::isMissingInputReply).orEmpty()
                            hasPartial = preview.isNotBlank()
                            if (!ended) emitPartial = preview
                        }
                    } else if (content.has("interimInputTranscription")) {
                        // Surface ~237 ms interim previews to UI without polluting finalized LiveText.
                        val interim = content.optJSONObject("interimInputTranscription")
                            ?.optStringOrNull("text")?.trim().orEmpty()
                        if (interim.isNotEmpty() && !Cleanup.isMissingInputReply(interim)) {
                            hasInterim = true
                            if (!ended) {
                                val base = transcript.text().takeUnless(Cleanup::isMissingInputReply).orEmpty()
                                val candidate = if (base.isEmpty()) interim else "$base $interim"
                                if (!Cleanup.isMissingInputReply(candidate)) {
                                    emitPartial = candidate
                                }
                            }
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
                            smartCleared || Cleanup.isMissingInputReply(finalText) -> {
                                recordFailLocked(ERR_LIVE_NO_SPEECH)
                                result.complete("")
                            }
                            finalText.isNotEmpty() -> {
                                completedNormally = true
                                shouldReplenish = replenishOnComplete
                                result.complete(finalText)
                                socket?.close(1000, "done")
                            }
                            turnDone -> {
                                recordFailLocked(ERR_LIVE_EMPTY_RESULT)
                                result.complete("")
                            }
                        }
                    }
                    Unit
                }
                if (shouldReplenish) {
                    // Replenish a clean idle HTTP/1.1 TLS socket for the next Live dictation
                    // (zero SMART session state reuse; saves 120-280 ms on back-to-back presses).
                    AppExecutors.netPool.execute { warmUpNetwork(forLiveWebSocket = true) }
                }
                emitPartial?.let(partial)
            }.onFailure { close(ERR_LIVE_SOCKET_FAILURE) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (synchronized(stateLock) { completedNormally }) return
            CachedDns.invalidate(HOST)
            close(response?.code?.takeIf { it in 400..599 } ?: ERR_LIVE_SOCKET_FAILURE)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (synchronized(stateLock) { completedNormally }) {
                runCatching { webSocket.close(1000, null) }
                return
            }
            close(if (code in 1000..4999) code else ERR_LIVE_SOCKET_CLOSED)
        }

        fun send(samples: FloatArray): Boolean {
            if (samples.isEmpty()) return !result.isDone
            synchronized(stateLock) {
                if (result.isDone || ended || endRequested) return false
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
                val ws = socket ?: return false
                pendingChunks.add(samples)
                pendingSampleCount += samples.size
                return if (pendingSampleCount >= chunkSamples) flushPendingLocked(ws) else true
            }
        }

        // Called by the same queue consumer as send(), always after the last PCM frame.
        fun endInput(): Boolean {
            var invokeEndSent = false
            val ok = synchronized(stateLock) {
                if (ended || result.isDone) return ended
                if (!socketReady) {
                    val elapsedMs = (nowNs() - createdNs) / 1_000_000L
                    // If audio was buffered and setup is still within budget, let setupComplete burst-flush
                    // instead of throwing away a nearly-ready socket on quick cellular utterances.
                    if (pendingSampleCount > 0 && elapsedMs < setupTimeoutMs) {
                        endRequested = true
                        return true
                    }
                    closeLocked(ERR_LIVE_NOT_READY)
                    return false
                }
                val ws = socket ?: run {
                    closeLocked(ERR_LIVE_NOT_READY)
                    return false
                }
                if (!flushPendingLocked(ws)) return false
                if (!ws.send("""{"realtimeInput":{"activityEnd":{}}}""")) {
                    closeLocked(ERR_LIVE_SEND_FAILED)
                    return false
                }
                endInputNs = nowNs()
                ended = true
                invokeEndSent = true
                true
            }
            if (invokeEndSent) onEndSent()
            return ok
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
            // If endInput deferred waiting for an almost-ready setupComplete, wait briefly for ready.
            val waitDeferred = synchronized(stateLock) { !socketReady && endRequested && !result.isDone }
            if (waitDeferred) {
                val elapsedMs = (nowNs() - createdNs) / 1_000_000L
                val waitMs = minOf((setupTimeoutMs - elapsedMs).coerceAtLeast(0L), 1_200L)
                try {
                    ready.get(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    synchronized(stateLock) {
                        if (!socketReady && !result.isDone) closeLocked(ERR_LIVE_NOT_READY)
                    }
                    return ""
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ""
                }
                val canContinue = synchronized(stateLock) { ended && !result.isDone }
                if (!canContinue) return result.getNow("")
            }
            val startedNs = nowNs()
            val recordedEndNs = synchronized(stateLock) { endInputNs }
            val retryMs = if (finishTimeoutMs == null) stallRetryMs(audioMs, hasPartial, hasInterim) else null
            try {
                if (retryMs != null) {
                    val retryOrigin = if (recordedEndNs != 0L) recordedEndNs else startedNs
                    // Mic release overlaps the Live wait. Count from activityEnd, not finish().
                    awaitResult(retryOrigin, retryMs)?.let { return it }
                    // If an interim landed during the initial wait, extend once to its interim-aware budget.
                    val refreshedMs = stallRetryMs(audioMs, hasPartial, hasInterim)
                    if (refreshedMs != null && refreshedMs > retryMs) {
                        awaitResult(retryOrigin, refreshedMs)?.let { return it }
                    }
                    if (refreshedMs != null || !hasInterim) {
                        synchronized(stateLock) {
                            if (result.isDone) return result.getNow("")
                            val text = transcript.text()
                            when {
                                text.isBlank() -> closeLocked(ERR_LIVE_SHORT_TIMEOUT)
                                Cleanup.isMissingInputReply(text) -> closeLocked(ERR_LIVE_NO_SPEECH)
                                else -> Unit // Let the recognizer finish its revision.
                            }
                            if (result.isDone) return result.getNow("")
                        }
                    }
                }
                val finishOrigin = if (finishTimeoutMs == null && recordedEndNs != 0L) recordedEndNs else startedNs
                awaitResult(finishOrigin, finishTimeoutMs ?: liveFinishTimeoutMs(audioMs))?.let { return it }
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
            pendingChunks.clear()
            pendingSampleCount = 0
            ready.complete(Unit)
            if (completedNormally) return
            recordFailLocked(code)
            result.complete("")
            socket?.cancel()
        }
    }
}
