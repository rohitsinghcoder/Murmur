package com.murmur.app

import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.Timeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class OptimizationVerificationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sineSpeech(durationMs: Int = 1200, amp: Float = 0.2f): FloatArray {
        val n = SAMPLE_RATE * durationMs / 1000
        return FloatArray(n) { i -> (amp * sin(2.0 * PI * 440.0 * i / SAMPLE_RATE)).toFloat() }
    }

    @Test
    fun cleanupGateSkipsOnlyShortCleanSmartUtterances() {
        assertTrue(CleanupGate.shouldSkipLlmCleanup("Sounds good.", CleanupStyle.Smart, Language.English, null, false))
        assertTrue(CleanupGate.shouldSkipLlmCleanup("On my way right now.", CleanupStyle.Smart, Language.English, "Hi!", false))
        assertTrue(CleanupGate.shouldSkipLlmCleanup("yes please", CleanupStyle.Smart, Language.English, null, false))
        assertTrue(CleanupGate.shouldSkipLlmCleanup("Thanks for the update, I will review the document and reply shortly.", CleanupStyle.Smart, Language.English, null, false))
        assertTrue(CleanupGate.shouldSkipLlmCleanup("Sounds good, I will share the report this afternoon.", CleanupStyle.Smart, Language.Auto, null, false))

        // Must NOT skip fillers, self-corrections, format commands, repeats, spoken numbers, >14 words, Polish, Voice-Edit, or mid-sentence.
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Um sounds good.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Five no wait six.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Hello new line world.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Let's go go now.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("One two three four five six seven eight.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(
            CleanupGate.shouldSkipLlmCleanup(
                "I will review the project document after our team meeting and send you my full feedback.",
                CleanupStyle.Smart,
                Language.English,
                null,
                false,
            ),
        )
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Sounds good.", CleanupStyle.Polish, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Sounds good.", CleanupStyle.Smart, Language.English, null, true))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Sounds good.", CleanupStyle.Smart, Language.English, "I think we should", false))
    }

    @Test
    fun cascadeUsesGroqFirstWhenLiveDiedMidRecordingWithServerFault() {
        val order = mutableListOf<String>()
        val outcome = TranscriptionCascade.run(
            hasLive = false,
            hasGroq = true,
            priorLiveFailureCode = 1011,
            canOffline = { false },
            isCancelled = { false },
            tryLive = { fail("Live already died mid-recording"); "" to "" },
            tryGeminiBatch = { order += "gemini"; "g" to "g" },
            tryGroq = { order += "groq"; Triple("hello", "Hello.", "Groq") },
            tryOffline = { order += "offline"; "" to "" },
        )
        assertEquals(CascadeTier.Groq, outcome.tier)
        assertEquals("Hello.", outcome.finalText)
        assertEquals(listOf("groq"), order)
    }

    @Test
    fun cascadeStillTriesGeminiBatchFirstOnNonServerMidRecordingDrop() {
        val order = mutableListOf<String>()
        val outcome = TranscriptionCascade.run(
            hasLive = false,
            hasGroq = true,
            priorLiveFailureCode = 1006,
            canOffline = { false },
            isCancelled = { false },
            tryLive = { "" to "" },
            tryGeminiBatch = { order += "gemini"; "ok" to "Ok." },
            tryGroq = { order += "groq"; Triple("q", "Q.", "Groq") },
            tryOffline = { "" to "" },
        )
        assertEquals(CascadeTier.GeminiBatch, outcome.tier)
        assertEquals(listOf("gemini"), order)
    }

    @Test
    fun incrementalSpeechTrackerAndPrepareBlocksMatchTrimAndNormalize() {
        val silence = FloatArray(SAMPLE_RATE / 2)
        val speech = sineSpeech(1000, amp = 0.08f)
        val full = FloatArray(silence.size * 2 + speech.size)
        speech.copyInto(full, silence.size)

        val chunks = mutableListOf<FloatArray>()
        val step = SAMPLE_RATE / 50 // 20 ms reads
        val tracker = AudioEncoder.IncrementalSpeechTracker()
        var pos = 0
        while (pos < full.size) {
            val chunk = full.copyOfRange(pos, minOf(pos + step, full.size))
            chunks += chunk
            tracker.add(chunk)
            pos += step
        }

        val bounds = tracker.bounds()
        assertTrue(bounds.hasSpeech)
        assertEquals(AudioEncoder.hasSpeech(chunks), bounds.hasSpeech)

        val fromBlocks = AudioEncoder.prepareBlocks(chunks, bounds)
        val fromConcat = AudioEncoder.trimAndNormalize(full)
        assertEquals(fromConcat.samples.size, fromBlocks.samples.size)
        assertEquals(fromConcat.peakRms, fromBlocks.peakRms, 1e-4f)
        for (i in fromConcat.samples.indices step 37) {
            assertTrue(abs(fromConcat.samples[i] - fromBlocks.samples[i]) < 1e-4f)
        }

        // Pure silence is rejected identically.
        val silentTracker = AudioEncoder.IncrementalSpeechTracker()
        silentTracker.add(FloatArray(SAMPLE_RATE))
        assertFalse(silentTracker.bounds().hasSpeech)
    }

    @Test
    fun engineOptimalCpuThreadsAdaptsToCoreCountAndBigLittleTopology() {
        // Fallback when /sys cpufreq isn't available
        assertEquals(2, Engine.optimalCpuThreads(2, emptyList()))
        assertEquals(4, Engine.optimalCpuThreads(8, emptyList()))
        // Snapdragon SM8850 (2x 4.6 GHz Prime + 6x 3.6 GHz Performance = all-big -> scales to 6)
        assertEquals(
            6,
            Engine.optimalCpuThreads(8, listOf(4_600_000L, 4_600_000L, 3_600_000L, 3_600_000L, 3_600_000L, 3_600_000L, 3_600_000L, 3_600_000L)),
        )
        // Classic big.LITTLE (1x 3.2 GHz + 3x 2.8 GHz + 4x 1.8 GHz E-cores -> excludes 4 E-cores -> 4)
        assertEquals(
            4,
            Engine.optimalCpuThreads(8, listOf(3_200_000L, 2_800_000L, 2_800_000L, 2_800_000L, 1_800_000L, 1_800_000L, 1_800_000L, 1_800_000L)),
        )
    }

    @Test
    fun geminiParseSupportsAudioTranscriptionFallbackAndMultiPartSpacing() {
        val fallbackJson = JSONObject(
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"audioTranscription":{"text":"Fallback transcript."}}]}}]}"""
        )
        assertEquals("Fallback transcript.", Gemini.parse(fallbackJson))

        val multiPart = JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Hello"},{"text":" world."}]}}]}""")
        assertEquals("Hello world.", Gemini.parse(multiPart))
        assertEquals("OpenAI", Gemini.parse(JSONObject(multiPart.toString().replace("Hello", "Open").replace(" world.", "AI"))))
    }

    @Test
    fun geminiLiveHandlesInterimPartialsAndDeferredEndInputWithBufferedAudio() {
        val sent = CopyOnWriteArrayList<String>()
        val closedCode = AtomicInteger(-1)
        lateinit var capturedListener: WebSocketListener
        lateinit var socket: WebSocket
        val factory = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                capturedListener = listener
                socket = object : WebSocket {
                    override fun request(): Request = request
                    override fun queueSize(): Long = 0L
                    override fun send(text: String): Boolean { sent += text; return true }
                    override fun send(bytes: ByteString): Boolean = true
                    override fun close(code: Int, reason: String?): Boolean { closedCode.set(code); return true }
                    override fun cancel() { closedCode.set(-2) }
                }
                return socket
            }
        }
        val partials = CopyOnWriteArrayList<String>()
        val session = Gemini.Session(
            key = "synthetic-key",
            options = Gemini.options(Language.English, smart = true, terms = emptyList()),
            socketFactory = factory,
            socketUrl = "wss://fake.local/live",
        )
        val stream = session.stream { partials += it }
        capturedListener.onOpen(socket, Response.Builder()
            .request(socket.request()).protocol(Protocol.HTTP_1_1).code(101).message("Switching").build())

        // Buffer real audio BEFORE setupComplete, then stop immediately.
        assertTrue(stream.send(sineSpeech(200)))
        assertTrue(stream.endInput())
        assertTrue(sent.none { it.contains("activityEnd") })

        val finishLatch = CountDownLatch(1)
        var result = ""
        Thread {
            result = stream.finish(200L)
            finishLatch.countDown()
        }.start()

        // setupComplete arrives -> flushes buffered audio + deferred activityEnd.
        capturedListener.onMessage(socket, """{"setupComplete":{}}""")
        assertTrue(sent.any { it.contains("activityStart") })
        assertTrue(sent.any { it.contains("audio/pcm") })
        assertEquals(1, sent.count { it.contains("activityEnd") })

        // Interim followed by final inputTranscription + turnComplete.
        capturedListener.onMessage(socket, """{"serverContent":{"interimInputTranscription":{"text":"Quick"}}}""")
        capturedListener.onMessage(socket, """{"serverContent":{"inputTranscription":{"text":"Quick test."},"turnComplete":true}}""")
        assertTrue(finishLatch.await(3, TimeUnit.SECONDS))
        assertEquals("Quick test.", result)
        assertEquals(1000, closedCode.get())
    }

    @Test
    fun groqModelsAndMultiCallCancelHandleWorkCorrectly() {
        assertEquals("openai/gpt-oss-20b", GroqClient.LLM_MODEL_PRIMARY)
        assertEquals("qwen/qwen3.8-27b", GroqClient.LLM_MODEL_FALLBACK)

        val cancelled1 = AtomicBoolean(false)
        val cancelled2 = AtomicBoolean(false)
        fun fakeCall(flag: AtomicBoolean) = object : Call {
            private val req = Request.Builder().url("https://fake.local").build()
            override fun request() = req
            override fun execute() = throw UnsupportedOperationException()
            override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException()
            override fun cancel() { flag.set(true) }
            override fun isExecuted() = false
            override fun isCanceled() = flag.get()
            override fun timeout() = Timeout.NONE
            override fun clone() = this
        }

        val handle = GroqClient.CancelHandle()
        val c1 = fakeCall(cancelled1)
        val c2 = fakeCall(cancelled2)
        handle.attach(c1)
        handle.attach(c2)
        handle.cancel()
        assertTrue(cancelled1.get())
        assertTrue(cancelled2.get())
    }

    @Test
    fun securePrefsFormatCheckAndSnapSignalGateMonotonicity() {
        assertTrue(SecurePrefs.hasValidCiphertextFormat("enc:v1:ivdata:cipherdata"))
        assertFalse(SecurePrefs.hasValidCiphertextFormat(null))
        assertFalse(SecurePrefs.hasValidCiphertextFormat(""))
        assertFalse(SecurePrefs.hasValidCiphertextFormat("gsk_plaintext"))
        assertFalse(SecurePrefs.hasValidCiphertextFormat("enc:v1:"))
        assertFalse(SecurePrefs.hasValidCiphertextFormat("enc:v1:onlyiv"))
        assertFalse(SecurePrefs.hasValidCiphertextFormat("enc:v1::cipher"))
        assertFalse(SecurePrefs.hasValidCiphertextFormat("enc:v1:iv:"))

        val gate = SnapSignalGate(debounceMs = 350L)
        assertTrue(gate.accept(seq = 5L, eventMs = 5000L))
        // Replayed older event timestamp must be rejected even with a new seq.
        assertFalse(gate.accept(seq = 6L, eventMs = 4500L))
        // After KeyService restart, seq resets to 1L but eventMs advances -> accepted.
        assertTrue(gate.accept(seq = 1L, eventMs = 10_000L))
    }

    @Test
    fun failedClipStoreSavePreparedAndTempSweep() {
        val dir = tmp.newFolder("clip-cache")
        val speech = sineSpeech(1000, amp = 0.25f)
        val prep = AudioEncoder.trimAndNormalize(speech)
        assertTrue(FailedClipStore.savePrepared(dir, prep, 1000L, "com.example.chat"))
        val decoded = FailedClipStore.wavBytesToFloats(FailedClipStore.wavFile(dir).readBytes())
        assertEquals(prep.samples.size, decoded.size)
        assertTrue(abs(prep.samples[100] - decoded[100]) < 0.001f)

        val stale = File(dir, "murmur-aac-stale.m4a").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(System.currentTimeMillis() - 10 * 60_000L)
        }
        val fresh = File(dir, "murmur-aac-fresh.m4a").apply {
            writeBytes(byteArrayOf(4, 5, 6))
        }
        FailedClipStore.sweepOrphanedTempFiles(dir)
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertTrue(FailedClipStore.wavFile(dir).exists())
    }
}
