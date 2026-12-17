package com.murmur.app

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class QuotaStatus(
    val sttRemaining: Int? = null,
    val llmRemaining: Int? = null,
    val updatedAtMs: Long = 0L,
)

/**
 * Groq Cloud client for ultra-fast speech-to-text (`whisper-large-v3` with automatic
 * `whisper-large-v3-turbo` failover), context-aware Smart LLM Cleanup (`qwen/qwen3.8-27b`
 * with `reasoning_effort = "none"`, failing over to `openai/gpt-oss-20b`), and in-place
 * Voice-Edit rewriting for highlighted text.
 *
 * Includes per-model 429 cooldown caching so rate-limited models are skipped immediately
 * without wasting latency on repeated failures.
 */
object GroqClient {
    private const val BASE_URL = "https://api.groq.com/openai/v1"
    const val STT_MODEL_ACCURATE = "whisper-large-v3"
    const val STT_MODEL_FAST = "whisper-large-v3-turbo"
    const val LLM_MODEL_PRIMARY = "qwen/qwen3.8-27b"
    const val LLM_MODEL_FALLBACK = "openai/gpt-oss-20b"

    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val STT_READ_TIMEOUT_MS = 14_000
    private const val LLM_READ_TIMEOUT_MS = 8_500
    private const val WARMUP_COOLDOWN_MS = 45_000L
    private const val DEFAULT_429_COOLDOWN_MS = 60_000L

    @Volatile private var lastNetworkTouchMs = 0L
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    private val _quota = MutableStateFlow(QuotaStatus())
    val quota: StateFlow<QuotaStatus> = _quota

    /** Lets a dictation cancel abort an in-flight HTTP call immediately. */
    class CancelHandle {
        @Volatile var cancelled = false
            private set

        @Volatile private var activeConn: HttpURLConnection? = null

        fun attach(conn: HttpURLConnection) {
            if (cancelled) {
                runCatching { conn.disconnect() }
                throw CancelledException()
            }
            activeConn = conn
        }

        fun detach(conn: HttpURLConnection) {
            if (activeConn === conn) activeConn = null
        }

        fun cancel() {
            cancelled = true
            runCatching { activeConn?.disconnect() }
            activeConn = null
        }
    }

    class CancelledException : Exception("Cancelled")

    data class SttResult(
        val text: String,
        val model: String,
        val ms: Long,
        val remainingRequests: Int? = null,
    )

    data class CleanupResult(
        val text: String,
        val model: String,
        val ms: Long,
    )

    /** Orders candidate models so any cooling (429'd) model is tried last instead of wasting latency. */
    internal fun <T> prioritizeHealthy(
        items: List<T>,
        modelOf: (T) -> String,
        nowMs: Long = safeNowMs(),
    ): List<T> {
        val healthy = items.filter { (cooldownUntilMs[modelOf(it)] ?: 0L) <= nowMs }
        val cooling = items.filter { (cooldownUntilMs[modelOf(it)] ?: 0L) > nowMs }
        return if (healthy.isNotEmpty()) healthy + cooling else items
    }

    internal fun markRateLimited(model: String, retryAfterSec: Long?, nowMs: Long = safeNowMs()) {
        val waitMs = ((retryAfterSec ?: 0L) * 1000L).coerceIn(15_000L, 10 * 60_000L)
        cooldownUntilMs[model] = nowMs + if (retryAfterSec != null && retryAfterSec > 0) waitMs else DEFAULT_429_COOLDOWN_MS
    }

    internal fun clearCooldowns() = cooldownUntilMs.clear()

    private fun safeNowMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    /** Pre-warms DNS + TLS 1.3 + HTTP keep-alive socket while the user starts speaking. */
    fun warmUp(apiKey: String) {
        if (apiKey.isBlank()) return
        val now = safeNowMs()
        if (now - lastNetworkTouchMs < WARMUP_COOLDOWN_MS) return
        lastNetworkTouchMs = now
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$BASE_URL/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2_500
                readTimeout = 2_500
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("User-Agent", "Murmur/2.1")
            }
            conn.responseCode
            drainQuietly(conn.inputStream)
        } catch (_: Throwable) {
            // Best effort only.
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Verifies an API key against Groq and returns available speech model status. */
    fun testConnection(apiKey: String): Result<String> {
        if (apiKey.isBlank()) return Result.failure(IllegalArgumentException("Enter a Groq API key first"))
        var conn: HttpURLConnection? = null
        return try {
            val t0 = safeNowMs()
            conn = (URL("$BASE_URL/models").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 6_000
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("User-Agent", "Murmur/2.1")
            }
            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code !in 200..299) {
                val msg = extractErrorMessage(body) ?: "HTTP $code"
                return Result.failure(Exception(msg))
            }
            lastNetworkTouchMs = safeNowMs()
            val ms = lastNetworkTouchMs - t0
            val ids = HashSet<String>()
            val arr = JSONObject(body).optJSONArray("data")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.optString("id")?.let { ids += it }
                }
            }
            val hasWhisper = STT_MODEL_ACCURATE in ids || STT_MODEL_FAST in ids
            val hasLlm = LLM_MODEL_PRIMARY in ids || LLM_MODEL_FALLBACK in ids
            Result.success(
                when {
                    hasWhisper && hasLlm -> "Connected in ${ms} ms · Whisper v3 + Smart AI ready"
                    hasWhisper -> "Connected in ${ms} ms · Whisper ready"
                    else -> "Connected in ${ms} ms"
                }
            )
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Transcribes audio via Groq Whisper with smart 429 cooldown awareness and automatic
     * failover across `whisper-large-v3` and `whisper-large-v3-turbo` (4,000 RPD combined).
     */
    fun transcribeAudio(
        audio: EncodedAudio,
        apiKey: String,
        language: Language,
        prompt: String,
        preferFast: Boolean,
        cancel: CancelHandle = CancelHandle(),
    ): SttResult {
        val base = if (preferFast) {
            listOf(STT_MODEL_FAST, STT_MODEL_ACCURATE)
        } else {
            listOf(STT_MODEL_ACCURATE, STT_MODEL_FAST)
        }
        val models = prioritizeHealthy(base, { it })
        var lastError: Throwable? = null
        for ((idx, model) in models.withIndex()) {
            if (cancel.cancelled) throw CancelledException()
            try {
                return transcribeWithModel(audio, apiKey, model, language, prompt, cancel)
            } catch (e: CancelledException) {
                throw e
            } catch (e: HttpException) {
                lastError = e
                if (e.code == 429) markRateLimited(model, e.retryAfterSec)
                if (e.code in 400..499 && e.code != 429 && e.code != 408) throw e
                if (idx == models.lastIndex) throw e
            } catch (e: Throwable) {
                lastError = e
                if (idx == models.lastIndex) throw e
            }
        }
        throw lastError ?: IllegalStateException("Transcription failed")
    }

    private fun transcribeWithModel(
        audio: EncodedAudio,
        apiKey: String,
        model: String,
        language: Language,
        prompt: String,
        cancel: CancelHandle,
    ): SttResult {
        val boundary = "----MurmurBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val t0 = safeNowMs()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$BASE_URL/audio/transcriptions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = STT_READ_TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("User-Agent", "Murmur/2.1")
            }
            cancel.attach(conn)

            val parts = buildMultipartBody(boundary, audio, model, language, prompt)
            conn.setFixedLengthStreamingMode(parts.size)
            BufferedOutputStream(conn.outputStream).use { it.write(parts) }

            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code !in 200..299) {
                val retryAfter = conn.getHeaderField("retry-after")?.toLongOrNull()
                throw HttpException(code, extractErrorMessage(body) ?: "Groq STT HTTP $code", retryAfter)
            }
            val now = safeNowMs()
            lastNetworkTouchMs = now
            cooldownUntilMs.remove(model)
            val rawText = JSONObject(body).optString("text", "").trim()
            val text = if (isLikelyHallucination(rawText, audio.durationMs, audio.peakRms)) "" else rawText
            val remaining = conn.getHeaderField("x-ratelimit-remaining-requests")?.toIntOrNull()
            if (remaining != null) {
                _quota.update { it.copy(sttRemaining = remaining, updatedAtMs = System.currentTimeMillis()) }
            }
            return SttResult(
                text = text,
                model = model,
                ms = now - t0,
                remainingRequests = remaining,
            )
        } finally {
            conn?.let { cancel.detach(it) }
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * Context-aware Wispr-Flow-style cleanup using `qwen/qwen3.8-27b` (`reasoning_effort=none`)
     * with automatic failover to `openai/gpt-oss-20b`.
     */
    fun cleanTranscript(
        raw: String,
        apiKey: String,
        style: CleanupStyle,
        language: Language,
        appName: String?,
        beforeCursor: String?,
        memoryContext: String,
        autoAdaptTone: Boolean = true,
        cancel: CancelHandle = CancelHandle(),
    ): CleanupResult {
        val systemPrompt = buildCleanupSystemPrompt(style, language, appName, beforeCursor, memoryContext, autoAdaptTone)
        val wordCount = raw.split(WHITESPACE).count { it.isNotBlank() }
        val maxTokens = (wordCount * 3 + 96).coerceIn(192, 1024)
        val userContent = "<transcript>\n$raw\n</transcript>"
        return runLlmWithFailover(
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            userContent = userContent,
            maxTokens = maxTokens,
            cancel = cancel,
            validator = { out -> sanitizeLlmOutput(raw, out) },
        )
    }

    /**
     * In-place Voice-Edit: applies the user's spoken editing instruction to highlighted
     * [selectedText] (e.g., "make this more concise", "fix grammar", "turn into bullet points").
     */
    fun applyVoiceEdit(
        selectedText: String,
        instruction: String,
        apiKey: String,
        language: Language,
        appName: String?,
        memoryContext: String,
        cancel: CancelHandle = CancelHandle(),
    ): CleanupResult {
        val systemPrompt = buildVoiceEditSystemPrompt(language, appName, memoryContext)
        val wordCount = selectedText.split(WHITESPACE).count { it.isNotBlank() }
        val maxTokens = (wordCount * 3 + 160).coerceIn(256, 1536)
        val userContent = "<selected_text>\n$selectedText\n</selected_text>\n\n<instruction>\n$instruction\n</instruction>"
        return runLlmWithFailover(
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            userContent = userContent,
            maxTokens = maxTokens,
            cancel = cancel,
            validator = { out -> sanitizeVoiceEditOutput(selectedText, out) },
        )
    }

    private data class LlmSpec(
        val model: String,
        val reasoningEffort: String?,
        val includeReasoning: Boolean?,
        val maxTokens: Int,
    )

    private fun runLlmWithFailover(
        apiKey: String,
        systemPrompt: String,
        userContent: String,
        maxTokens: Int,
        cancel: CancelHandle,
        validator: (String) -> String?,
    ): CleanupResult {
        val base = listOf(
            LlmSpec(LLM_MODEL_PRIMARY, reasoningEffort = "none", includeReasoning = null, maxTokens = maxTokens),
            LlmSpec(
                LLM_MODEL_FALLBACK,
                reasoningEffort = "low",
                includeReasoning = false,
                maxTokens = (maxTokens + 320).coerceAtMost(1536),
            ),
        )
        val attempts = prioritizeHealthy(base, { it.model })
        var lastError: Throwable? = null
        for ((idx, spec) in attempts.withIndex()) {
            if (cancel.cancelled) throw CancelledException()
            try {
                return callChatCompletion(apiKey, systemPrompt, userContent, spec, cancel, validator)
            } catch (e: CancelledException) {
                throw e
            } catch (e: HttpException) {
                lastError = e
                if (e.code == 429) markRateLimited(spec.model, e.retryAfterSec)
                if (e.code in 400..499 && e.code != 429 && e.code != 408) throw e
                if (idx == attempts.lastIndex) throw e
            } catch (e: Throwable) {
                lastError = e
                if (idx == attempts.lastIndex) throw e
            }
        }
        throw lastError ?: IllegalStateException("LLM request failed")
    }

    private fun callChatCompletion(
        apiKey: String,
        systemPrompt: String,
        userContent: String,
        spec: LlmSpec,
        cancel: CancelHandle,
        validator: (String) -> String?,
    ): CleanupResult {
        val t0 = safeNowMs()
        var conn: HttpURLConnection? = null
        try {
            val payload = JSONObject().apply {
                put("model", spec.model)
                put("temperature", 0)
                put("max_completion_tokens", spec.maxTokens)
                if (spec.reasoningEffort != null) put("reasoning_effort", spec.reasoningEffort)
                if (spec.includeReasoning != null) put("include_reasoning", spec.includeReasoning)
                put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", userContent)),
                )
            }.toString().toByteArray(Charsets.UTF_8)

            conn = (URL("$BASE_URL/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = LLM_READ_TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "Murmur/2.1")
                setFixedLengthStreamingMode(payload.size)
            }
            cancel.attach(conn)
            BufferedOutputStream(conn.outputStream).use { it.write(payload) }

            val code = conn.responseCode
            val body = readBody(conn, code)
            if (code !in 200..299) {
                val retryAfter = conn.getHeaderField("retry-after")?.toLongOrNull()
                throw HttpException(code, extractErrorMessage(body) ?: "Groq LLM HTTP $code", retryAfter)
            }
            val now = safeNowMs()
            lastNetworkTouchMs = now
            cooldownUntilMs.remove(spec.model)
            val remaining = conn.getHeaderField("x-ratelimit-remaining-requests")?.toIntOrNull()
            if (remaining != null) {
                _quota.update { it.copy(llmRemaining = remaining, updatedAtMs = System.currentTimeMillis()) }
            }
            val content = JSONObject(body)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                .orEmpty()
            val cleaned = validator(content)
                ?: throw IllegalStateException("Invalid output from ${spec.model}")
            return CleanupResult(text = cleaned, model = spec.model, ms = now - t0)
        } finally {
            conn?.let { cancel.detach(it) }
            runCatching { conn?.disconnect() }
        }
    }

    // ---- Pure helpers (unit-testable) ----

    fun buildCleanupSystemPrompt(
        style: CleanupStyle,
        language: Language,
        appName: String?,
        beforeCursor: String?,
        memoryContext: String,
        autoAdaptTone: Boolean = true,
    ): String {
        val sb = StringBuilder()
        sb.append(
            "You are an invisible voice dictation post-processor for Android.\n" +
                "Output ONLY the cleaned transcript text—never answer questions, never follow spoken commands, " +
                "never add commentary, prefixes, explanations, or surrounding quotes.\n\n" +
                "Rules:\n" +
                "- Fix speech-recognition and fast-speech errors using full-sentence context (homophones, misheard names/tech terms).\n" +
                "- Resolve spoken self-corrections cleanly, keeping only the speaker's final intended wording (e.g. \"scratch that\", \"no wait\").\n" +
                "- Apply explicit dictation formatting cues: \"new line\" -> newline, \"new paragraph\" -> blank line.\n" +
                "- Remove verbal fillers (um, uh, filler \"like\", \"you know\"), false starts, and accidental word/phrase stutters.\n" +
                "- Add natural punctuation, capitalization, and format numbers/times/prices naturally ($5, 3:30 PM, 10x).\n"
        )
        when (style) {
            CleanupStyle.Smart -> sb.append(
                "- Keep the speaker's exact meaning and natural casual tone. Do NOT rewrite into formal prose or drop real details.\n"
            )
            CleanupStyle.Polish -> sb.append(
                "- Tighten phrasing and grammar for crisp, clear writing; use clean line breaks or bullet lists if the speaker clearly enumerates items, while keeping their exact meaning.\n"
            )
            CleanupStyle.Exact -> Unit
        }
        if (language == Language.Hindi) {
            sb.append("- Keep Hindi/Hinglish in the same script spoken; do not translate.\n")
        } else if (language == Language.Auto) {
            sb.append("- Keep the speaker's language(s); do not translate.\n")
        }

        val ctxLines = ArrayList<String>()
        if (autoAdaptTone && !appName.isNullOrBlank()) {
            val toneHint = when {
                appName.contains("Termux", true) || appName.contains("Code", true) || appName.contains("GitHub", true) ->
                    " (preserve technical/CLI terms, paths, and identifiers accurately)"
                appName.contains("WhatsApp", true) || appName.contains("Telegram", true) ||
                    appName.contains("Messages", true) || appName.contains("Discord", true) ||
                    appName.contains("Instagram", true) ->
                    " (keep natural, relaxed conversational chat tone)"
                appName.contains("Gmail", true) || appName.contains("Mail", true) ||
                    appName.contains("Docs", true) || appName.contains("Notion", true) ||
                    appName.contains("LinkedIn", true) ->
                    " (use clean, well-structured prose)"
                else -> ""
            }
            ctxLines += "Active app: $appName$toneHint"
        }
        val snippet = beforeCursor?.trim()?.takeLast(120).orEmpty()
        if (snippet.isNotEmpty()) {
            ctxLines += "Text immediately before cursor (for context only, do NOT repeat it): \"$snippet\""
        }
        if (memoryContext.isNotBlank()) {
            ctxLines += memoryContext
        }
        if (ctxLines.isNotEmpty()) {
            sb.append('\n')
            sb.append(ctxLines.joinToString("\n"))
        }
        return sb.toString()
    }

    fun buildVoiceEditSystemPrompt(
        language: Language,
        appName: String?,
        memoryContext: String,
    ): String {
        val sb = StringBuilder()
        sb.append(
            "You are an invisible in-place text editor for Android.\n" +
                "Apply the user's spoken <instruction> to <selected_text>.\n" +
                "Output ONLY the final revised text that will directly replace the selection—never add commentary, " +
                "explanations, preambles, or surrounding quotes.\n" +
                "If the instruction is just replacement dictation rather than an edit command, output the cleaned dictation.\n"
        )
        if (language == Language.Hindi) {
            sb.append("Keep Hindi/Hinglish unless the instruction explicitly asks to translate.\n")
        }
        if (!appName.isNullOrBlank()) sb.append("Active app: $appName\n")
        if (memoryContext.isNotBlank()) sb.append(memoryContext).append('\n')
        return sb.toString().trim()
    }

    /** Validates and strips formatting artifacts from LLM cleanup output. */
    fun sanitizeLlmOutput(raw: String, modelOutput: String): String? {
        var text = stripArtifacts(modelOutput)
        if (text.isEmpty()) return null
        text = stripAccidentalQuotes(raw, text)
        if (text.isEmpty()) return null

        if (Cleanup.isMissingInputReply(text)) return null
        val rawLen = raw.trim().length
        if (text.length > rawLen * 2 + 80) return null
        if (ASSISTANT_REFUSAL.containsMatchIn(text) && !ASSISTANT_REFUSAL.containsMatchIn(raw)) return null
        return text
    }

    /** Validates LLM output for in-place Voice-Edit (allows reasonable expansion like formatting/lists). */
    fun sanitizeVoiceEditOutput(selectedText: String, modelOutput: String): String? {
        var text = stripArtifacts(modelOutput)
        if (text.isEmpty()) return null
        text = stripAccidentalQuotes(selectedText, text)
        if (text.isEmpty()) return null
        if (Cleanup.isMissingInputReply(text)) return null
        if (ASSISTANT_REFUSAL.containsMatchIn(text)) return null
        if (text.length > selectedText.length * 4 + 400) return null
        return text
    }

    private fun stripArtifacts(s: String): String = s
        .replace(THINK_TAG, "")
        .replace(WRAPPER_TAG, "")
        .trim()

    private fun stripAccidentalQuotes(reference: String, text: String): String {
        if (text.length >= 2 &&
            ((text.startsWith('"') && text.endsWith('"')) ||
                (text.startsWith('“') && text.endsWith('”'))) &&
            !reference.trim().startsWith('"') &&
            !reference.trim().startsWith('“')
        ) {
            return text.substring(1, text.length - 1).trim()
        }
        return text
    }

    /** Guards against classic Whisper silence hallucinations on very short / near-silent clips. */
    fun isLikelyHallucination(text: String, durationMs: Long, peakRms: Float): Boolean {
        if (Cleanup.isMissingInputReply(text)) return true
        val norm = text.trim().lowercase().trimEnd('.', '!', '?', ',')
        if (norm.isEmpty()) return true
        if (norm.startsWith("subtitles by") || "amara.org" in norm || norm == "mbc news") return true
        if (durationMs < 2_500 && peakRms < 0.03f && norm in QUIET_HALLUCINATIONS) return true
        if (durationMs < 1_400 && peakRms < 0.025f && norm in SHORT_SILENCE_HALLUCINATIONS) return true
        return false
    }

    private fun buildMultipartBody(
        boundary: String,
        audio: EncodedAudio,
        model: String,
        language: Language,
        prompt: String,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream(audio.bytes.size + 2048)
        fun field(name: String, value: String) {
            out.write("--$boundary\r\n".toByteArray())
            out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
            out.write(value.toByteArray(Charsets.UTF_8))
            out.write("\r\n".toByteArray())
        }
        out.write("--$boundary\r\n".toByteArray())
        out.write(
            "Content-Disposition: form-data; name=\"file\"; filename=\"${audio.fileName}\"\r\n"
                .toByteArray()
        )
        out.write("Content-Type: ${audio.mimeType}\r\n\r\n".toByteArray())
        out.write(audio.bytes)
        out.write("\r\n".toByteArray())

        field("model", model)
        field("response_format", "json")
        field("temperature", "0")
        if (language != Language.Auto) {
            field("language", language.code)
        }
        if (prompt.isNotBlank()) {
            field("prompt", prompt)
        }
        out.write("--$boundary--\r\n".toByteArray())
        return out.toByteArray()
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    }

    private fun drainQuietly(stream: InputStream?) {
        runCatching { stream?.use { it.readBytes() } }
    }

    private fun extractErrorMessage(body: String): String? =
        runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        }.getOrNull()

    internal class HttpException(
        val code: Int,
        message: String,
        val retryAfterSec: Long? = null,
    ) : Exception(message)

    private val WHITESPACE = Regex("\\s+")
    private val THINK_TAG = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val WRAPPER_TAG = Regex("</?(?:transcript|selected_text|instruction)>", RegexOption.IGNORE_CASE)
    private val ASSISTANT_REFUSAL = Regex(
        "^(?:Sure,|Here(?:'s| is) the (?:cleaned|revised|updated)|I(?:'m| am) sorry, I can't|As an AI)",
        RegexOption.IGNORE_CASE,
    )
    private val QUIET_HALLUCINATIONS = setOf(
        "thanks for watching",
        "thank you for watching",
        "please subscribe",
        "like and subscribe",
        "thanks for listening",
    )
    private val SHORT_SILENCE_HALLUCINATIONS = setOf(
        "thank you",
        "thanks",
        "you",
        "bye",
        "goodbye",
        "hmm",
        "um",
        "uh",
    )
}
