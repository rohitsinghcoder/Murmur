package com.murmur.app

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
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
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false)
            .retryOnConnectionFailure(false).readTimeout(60, TimeUnit.SECONDS).build()
    }

    /** Pre-initializes the local HTTP client off the UI thread without sending network traffic. */
    fun warmUp() {
        client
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
        val result = data.getJSONArray("candidates").getJSONObject(0)
        check(result.optString("finishReason") == "STOP") { "Incomplete transcript" }
        val parts = result.getJSONObject("content").getJSONArray("parts")
        return buildString {
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (!part.optBoolean("thought")) append(part.optString("text"))
            }
        }.trim()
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

        fun stream(partial: (String) -> Unit): Stream =
            Stream(key, options, partial, socketFactory, socketUrl).also {
                live = it
                if (cancelled) it.close()
            }

        fun transcribe(wav: ByteArray): String {
            if (cancelled) throw IOException("Cancelled")
            val audio = JSONObject().put("mimeType", "audio/wav").put("data", Base64.getEncoder().encodeToString(wav))
            val content = JSONObject().put("parts", JSONArray().put(JSONObject().put("inlineData", audio)))
            val body = JSONObject().put("contents", JSONArray().put(content))
                .put("generationConfig", JSONObject().put("audioTranscriptionConfig", options))
                .toString().toRequestBody("application/json".toMediaType())
            val task = callFactory.newCall(request("$baseUrl/$MODEL:generateContent", key).post(body).build())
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

    // One manual turn. Only the mic worker waits for setup, while the reader queues audio.
    class Stream(
        key: String,
        options: JSONObject,
        private val partial: (String) -> Unit,
        socketFactory: WebSocket.Factory = client,
        socketUrl: String = SOCKET,
    ) : WebSocketListener() {
        private val ready = CompletableFuture<Unit>()
        private val result = CompletableFuture<String>()
        private val transcript = LiveText(options.optString("mode") == "SMART")
        @Volatile private var ended = false
        private val setup = JSONObject().put("model", "models/$LIVE")
            .put("generationConfig", JSONObject("""{"responseModalities":["TEXT"]}"""))
            .put("realtimeInputConfig", JSONObject("""{"automaticActivityDetection":{"disabled":true}}"""))
            .put("inputAudioTranscription", options)
        private val socket = socketFactory.newWebSocket(request(socketUrl, key).build(), this)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (result.isDone) {
                webSocket.cancel()
                return
            }
            webSocket.send(JSONObject().put("setup", setup).toString())
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (result.isDone) return
            runCatching {
                val msg = JSONObject(text)
                if (msg.has("error") || msg.has("goAway")) return close()
                if (msg.has("setupComplete")) {
                    webSocket.send("""{"realtimeInput":{"activityStart":{}}}""")
                    ready.complete(Unit)
                }
                val content = msg.optJSONObject("serverContent") ?: return
                if (content.has("inputTranscription")) {
                    transcript.accept(content)
                    if (!ended) partial(transcript.text())
                }
                if (content.optBoolean("turnComplete") || content.optBoolean("generationComplete")) {
                    result.complete(if (ended) transcript.text() else "")
                }
            }.onFailure { close() }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = close()
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = close()

        fun send(samples: FloatArray): Boolean = runCatching {
            ready.get(10, TimeUnit.SECONDS)
            if (result.isDone) return false
            val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) pcm.putShort((sample.coerceIn(-1f, 1f) * 32767).toInt().toShort())
            val audio = JSONObject().put("mimeType", "audio/pcm;rate=16000")
                .put("data", Base64.getEncoder().encodeToString(pcm.array()))
            socket.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
        }.getOrDefault(false)

        // Called by the same queue consumer as send(), always after the last PCM frame.
        fun endInput() {
            if (ended || result.isDone) return
            if (!ready.isDone) {
                close()
                return
            }
            ended = true
            if (!socket.send("""{"realtimeInput":{"activityEnd":{}}}""")) close()
        }

        fun finish(): String {
            endInput()
            return runCatching { result.get(15, TimeUnit.SECONDS) }.getOrDefault("")
        }

        fun close() {
            result.complete("")
            ready.complete(Unit)
            socket.cancel()
        }
    }
}
