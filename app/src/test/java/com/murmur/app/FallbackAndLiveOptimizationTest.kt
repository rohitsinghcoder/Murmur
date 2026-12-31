package com.murmur.app

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import okio.Timeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FallbackAndLiveOptimizationTest {

    private class FakeSocket(private val req: Request) : WebSocket {
        val sent = CopyOnWriteArrayList<String>()
        val cancelled = AtomicBoolean(false)

        override fun request(): Request = req
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean {
            if (cancelled.get()) return false
            sent += text
            return true
        }
        override fun send(bytes: ByteString): Boolean = !cancelled.get()
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() { cancelled.set(true) }
    }

    private class FakeSocketFactory : WebSocket.Factory {
        lateinit var lastRequest: Request
        lateinit var lastSocket: FakeSocket
        lateinit var lastListener: WebSocketListener

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            lastRequest = request
            lastListener = listener
            lastSocket = FakeSocket(request)
            return lastSocket
        }

        fun open() {
            val resp = Response.Builder()
                .request(lastRequest)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .build()
            lastListener.onOpen(lastSocket, resp)
        }

        fun receive(json: String) = lastListener.onMessage(lastSocket, json)

        fun fail(code: Int? = null) {
            val resp = code?.let {
                Response.Builder()
                    .request(lastRequest)
                    .protocol(Protocol.HTTP_1_1)
                    .code(it)
                    .message("Error")
                    .build()
            }
            lastListener.onFailure(lastSocket, IOException("boom"), resp)
        }
    }

    private class FakeCallFactory(
        private val respond: (Request, String) -> Response,
    ) : Call.Factory {
        val requests = CopyOnWriteArrayList<Pair<Request, String>>()

        override fun newCall(request: Request): Call = object : Call {
            private val cancelled = AtomicBoolean(false)
            private val executed = AtomicBoolean(false)

            override fun request(): Request = request
            override fun execute(): Response {
                executed.set(true)
                val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                requests += request to body
                return respond(request, body)
            }
            override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException()
            override fun cancel() { cancelled.set(true) }
            override fun isExecuted(): Boolean = executed.get()
            override fun isCanceled(): Boolean = cancelled.get()
            override fun timeout(): Timeout = Timeout.NONE
            override fun clone(): Call = newCall(request)
        }
    }

    private val missingTextReply = "The user did not provide any text to process. " +
        "Please provide the text you would like me to work on."

    @Test
    fun missingTextReplyNeverBecomesAPreviewOrTriggersAnotherTranscription() {
        for (completion in listOf("generationComplete", "turnComplete")) {
            val factory = FakeSocketFactory()
            val options = Gemini.options(Language.English, smart = true, terms = emptyList())
            val session = Gemini.Session("test-key", options, socketFactory = factory)
            val previews = mutableListOf<String>()
            val stream = session.stream(finishTimeoutMs = 100) { previews += it }
            factory.open()
            factory.receive("""{"setupComplete":{}}""")
            factory.receive("""{"serverContent":{"inputTranscription":{"text":"$missingTextReply"}}}""")
            assertFalse(stream.hasPartial)
            assertTrue(previews.none { it.isNotBlank() })
            assertTrue(stream.endInput())
            factory.receive("""{"serverContent":{"$completion":true}}""")
            val out = TranscriptionCascade.run(
                hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
                tryLive = { stream.finish().let { it to it } },
                liveFailureCode = { stream.failCode },
                tryGeminiBatch = { error("Unexpected retry") },
                tryGroq = { error("Unexpected retry") },
                tryOffline = { error("Unexpected retry") },
                onBatchFailure = { fail("Unexpected retry") },
            )
            assertEquals(Gemini.ERR_LIVE_NO_SPEECH, stream.failCode)
            assertEquals(CascadeOutcome(), out)
        }
    }

    @Test
    fun missingTextIsRejectedAcrossCloudProvidersButRealRequestsAreKept() {
        val batch = JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[
            {"text":"The user did not provide any text to process.\n"},
            {"text":"Please provide the text you’d like me to work on."}]}}]}""")
        assertEquals("", Gemini.parse(batch))
        assertTrue(GroqClient.isLikelyHallucination(missingTextReply, 5000, 0.2f))
        assertNull(GroqClient.sanitizeLlmOutput("the instructions I recorded", missingTextReply))
        assertNull(GroqClient.sanitizeVoiceEditOutput("The selected text", missingTextReply))
        assertTrue(Cleanup.isMissingInputReply("NO TEXT WAS PROVIDED TO TRANSCRIBE."))
        assertFalse(Cleanup.isMissingInputReply("Please provide the text for tomorrow's meeting."))
        assertFalse(Cleanup.isMissingInputReply("Please send the text you'd like me to edit."))
        assertFalse(Cleanup.isMissingInputReply("You didn't provide any text."))
        assertFalse(Cleanup.isMissingInputReply("It says: $missingTextReply"))
        assertFalse(Cleanup.isMissingInputReply("The user did not provide any text to process the order."))
    }

    // ---- 4-tier fallback chain & zero-RAM offline guarantees ----

    @Test
    fun cascadeStopsAtFirstSuccessfulTierInStrictOrder() {
        val calls = mutableListOf<String>()
        var unloaded = 0

        // 1. Live succeeds -> never hits Gemini batch, Groq, or Offline.
        val liveWin = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { error("Unexpected disk access") }, isCancelled = { false },
            tryLive = { calls += "live"; "hello" to "Hello." },
            tryGeminiBatch = { calls += "batch"; "b" to "B" },
            tryGroq = { calls += "groq"; Triple("g", "G", "Groq") },
            tryOffline = { calls += "offline"; "o" to "O" },
            onOfflineFinally = { unloaded++ },
        )
        assertEquals(CascadeTier.Live, liveWin.tier)
        assertEquals("Hello.", liveWin.finalText)
        assertEquals(listOf("live"), calls)
        assertEquals(0, unloaded)

        // 2. Live fails -> Gemini batch succeeds -> never hits Groq or Offline.
        calls.clear()
        val batchWin = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; "hi" to "Hi." },
            tryGroq = { calls += "groq"; Triple("g", "G", "Groq") },
            tryOffline = { calls += "offline"; "o" to "O" },
            onOfflineFinally = { unloaded++ },
        )
        assertEquals(CascadeTier.GeminiBatch, batchWin.tier)
        assertEquals("Hi.", batchWin.finalText)
        assertEquals(listOf("live", "batch"), calls)
        assertEquals(0, unloaded)

        // 3. Live & Gemini fail -> Groq succeeds -> Offline NEVER loaded.
        calls.clear()
        val groqWin = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; throw Gemini.Failure(503) },
            tryGroq = { calls += "groq"; Triple("raw", "Clean text.", "Groq") },
            tryOffline = { calls += "offline"; "o" to "O" },
            onOfflineFinally = { unloaded++ },
        )
        assertEquals(CascadeTier.Groq, groqWin.tier)
        assertEquals("Clean text.", groqWin.finalText)
        assertEquals("Groq", groqWin.source)
        assertEquals(listOf("live", "batch", "groq"), calls)
        assertEquals(0, unloaded)
    }

    @Test
    fun cascadeUsesOfflineOnlyAsLastResortAndAlwaysUnloadsAfter() {
        val calls = mutableListOf<String>()
        var unloaded = 0
        var batchErr: Throwable? = null
        var groqErr: Throwable? = null

        val offlineWin = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; throw Gemini.Failure(429) },
            tryGroq = { calls += "groq"; throw GroqClient.HttpException(503, "busy") },
            tryOffline = { calls += "offline"; "local raw" to "Local raw." },
            onBatchFailure = { batchErr = it },
            onGroqFailure = { groqErr = it },
            onOfflineFinally = { unloaded++ },
        )
        assertEquals(CascadeTier.Offline, offlineWin.tier)
        assertEquals("Local raw.", offlineWin.finalText)
        assertEquals(listOf("live", "batch", "groq", "offline"), calls)
        assertEquals(429, classifyGeminiError(batchErr))
        assertEquals(503, classifyGroqError(groqErr))
        assertEquals(1, unloaded)

        // Even if Offline throws, onOfflineFinally MUST still run so RAM is freed.
        calls.clear()
        unloaded = 0
        val allFailed = TranscriptionCascade.run(
            hasLive = false, hasGroq = false, canOffline = { true }, isCancelled = { false },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; throw Gemini.Failure(500) },
            tryGroq = { calls += "groq"; Triple("", "", "") },
            tryOffline = { calls += "offline"; throw RuntimeException("oom") },
            onOfflineFinally = { unloaded++ },
        )
        assertNull(allFailed.tier)
        assertTrue(allFailed.primaryFailure is Gemini.Failure)
        assertEquals(listOf("batch", "offline"), calls)
        assertEquals(1, unloaded)
    }

    @Test
    fun cascadeStopsImmediatelyOnCancelAndSkipsOfflineForVoiceEdit() {
        val calls = mutableListOf<String>()
        var cancelled = false

        val cancelledOut = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true },
            isCancelled = { cancelled },
            tryLive = { calls += "live"; cancelled = true; "" to "" },
            tryGeminiBatch = { calls += "batch"; "b" to "B" },
            tryGroq = { calls += "groq"; Triple("g", "G", "Groq") },
            tryOffline = { calls += "offline"; "o" to "O" },
        )
        assertTrue(cancelledOut.cancelled)
        assertEquals(listOf("live"), calls)

        // Voice-edit (hasLive=false, canOffline=false) falls back from Gemini -> Groq only.
        calls.clear()
        val editOut = TranscriptionCascade.run(
            hasLive = false, hasGroq = true, canOffline = { false }, isCancelled = { false },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; throw IOException("timeout") },
            tryGroq = { calls += "groq"; Triple("make shorter", "Short.", "Groq Edit") },
            tryOffline = { calls += "offline"; "o" to "O" },
        )
        assertEquals(CascadeTier.Groq, editOut.tier)
        assertEquals("Groq Edit", editOut.source)
        assertEquals(listOf("batch", "groq"), calls)
    }

    @Test
    fun cascadeStopsImmediatelyWhenBatchGeminiCleanlyConfirmsNoSpeech() {
        val calls = mutableListOf<String>()
        var unloaded = 0
        var batchCode = -1

        val out = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; "" to "" },
            tryGroq = { calls += "groq"; Triple("g", "G", "Groq") },
            tryOffline = { calls += "offline"; "o" to "O" },
            onBatchFailure = { batchCode = classifyGeminiError(it) },
            onOfflineFinally = { unloaded++ },
        )
        assertNull(out.tier)
        assertNull(out.primaryFailure)
        assertEquals(Gemini.ERR_BATCH_EMPTY, batchCode)
        assertEquals(listOf("live", "batch"), calls)
        assertEquals(0, unloaded)
    }

    @Test
    fun cascadePrefersGroqFirstOnLiveServerFaultButKeepsGeminiBatchAsBackup() {
        assertTrue(isLiveServerFault(1011))
        assertTrue(isLiveServerFault(1012))
        assertTrue(isLiveServerFault(1013))
        assertTrue(isLiveServerFault(429))
        assertTrue(isLiveServerFault(503))
        assertTrue(isLiveServerFault(Gemini.ERR_LIVE_SERVER_ERROR))
        assertFalse(isLiveServerFault(Gemini.ERR_LIVE_FINISH_TIMEOUT))
        assertFalse(isLiveServerFault(Gemini.ERR_LIVE_GO_AWAY))
        assertFalse(isLiveServerFault(Gemini.ERR_LIVE_EMPTY_RESULT))
        assertFalse(isLiveServerFault(0))

        val calls = mutableListOf<String>()
        var unloaded = 0

        // Live server fault (e.g. 1011) with Groq configured -> Groq runs before Gemini Batch.
        val groqFastWin = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
            liveFailureCode = { 1011 },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; "b" to "B" },
            tryGroq = { calls += "groq"; Triple("raw", "Fast groq.", "Groq") },
            tryOffline = { calls += "offline"; "o" to "O" },
            onOfflineFinally = { unloaded++ },
        )
        assertEquals(CascadeTier.Groq, groqFastWin.tier)
        assertEquals("Fast groq.", groqFastWin.finalText)
        assertEquals(listOf("live", "groq"), calls)
        assertEquals(0, unloaded)

        // If Groq also fails on a Live server fault, Gemini Batch still runs before Offline.
        calls.clear()
        val batchBackupWin = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
            liveFailureCode = { 503 },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; "raw" to "Gemini backup." },
            tryGroq = { calls += "groq"; throw GroqClient.HttpException(429, "limit") },
            tryOffline = { calls += "offline"; "o" to "O" },
            onOfflineFinally = { unloaded++ },
        )
        assertEquals(CascadeTier.GeminiBatch, batchBackupWin.tier)
        assertEquals("Gemini backup.", batchBackupWin.finalText)
        assertEquals(listOf("live", "groq", "batch"), calls)
        assertEquals(0, unloaded)

        // Non-server Live glitch (e.g. finish timeout) keeps Gemini Batch ahead of Groq.
        calls.clear()
        val geminiStillFirst = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { true }, isCancelled = { false },
            liveFailureCode = { Gemini.ERR_LIVE_FINISH_TIMEOUT },
            tryLive = { calls += "live"; "" to "" },
            tryGeminiBatch = { calls += "batch"; "raw" to "Gemini kept first." },
            tryGroq = { calls += "groq"; Triple("g", "G", "Groq") },
            tryOffline = { calls += "offline"; "o" to "O" },
            onOfflineFinally = { unloaded++ },
        )
        assertEquals(CascadeTier.GeminiBatch, geminiStillFirst.tier)
        assertEquals(listOf("live", "batch"), calls)
        assertEquals(0, unloaded)
    }

    @Test
    fun errorClassifiersReturnExpectedNumericCodes() {
        assertEquals(Gemini.ERR_BATCH_EMPTY, classifyGeminiError(null))
        assertEquals(429, classifyGeminiError(Gemini.Failure(429)))
        assertEquals(Gemini.ERR_BATCH_INCOMPLETE, classifyGeminiError(IllegalStateException("Incomplete")))
        assertEquals(Gemini.ERR_BATCH_IO, classifyGeminiError(IOException("reset")))

        assertEquals(Gemini.ERR_BATCH_EMPTY, classifyGroqError(null))
        assertEquals(429, classifyGroqError(GroqClient.HttpException(429, "limit")))
        assertEquals(Gemini.ERR_BATCH_IO, classifyGroqError(IOException("timeout")))
    }

    // ---- Gemini Live buffering, batching, timeouts & error codes ----

    @Test
    fun liveBuffersPreSetupAudioBatchesFramesAndFlushesAllSamplesBeforeActivityEnd() {
        val factory = FakeSocketFactory()
        val options = Gemini.options(Language.English, smart = true, terms = emptyList())
        val session = Gemini.Session("test-key", options, socketFactory = factory, socketUrl = "wss://fake.local/live")
        val stream = session.stream(chunkSamples = 2560) {}

        // Send 2 x 800-sample (50 ms) chunks BEFORE setupComplete arrives -> must NOT block or lose samples.
        assertTrue(stream.send(FloatArray(800) { 0.25f }))
        assertTrue(stream.send(FloatArray(800) { 0.25f }))

        factory.open()
        factory.receive("""{"setupComplete":{}}""")

        // Setup, activityStart, and the flushed 1600-sample pre-setup frame must all be sent in order.
        assertEquals(3, factory.lastSocket.sent.size)
        assertTrue(factory.lastSocket.sent[1].contains("activityStart"))
        val preData = JSONObject(factory.lastSocket.sent[2])
            .getJSONObject("realtimeInput").getJSONObject("audio").getString("data")
        assertEquals(1600 * 2, Base64.getDecoder().decode(preData).size)

        // Send 3 x 800-sample chunks (2400 < 2560) -> buffered into 0 extra frames yet.
        repeat(3) { assertTrue(stream.send(FloatArray(800) { 0.1f })) }
        assertEquals(3, factory.lastSocket.sent.size)

        // 4th 800-sample chunk crosses 2560 -> flushes all 3200 samples in 1 frame.
        assertTrue(stream.send(FloatArray(800) { 0.1f }))
        assertEquals(4, factory.lastSocket.sent.size)
        val batchData = JSONObject(factory.lastSocket.sent[3])
            .getJSONObject("realtimeInput").getJSONObject("audio").getString("data")
        assertEquals(3200 * 2, Base64.getDecoder().decode(batchData).size)

        // Trailing 400-sample tail must flush right BEFORE activityEnd (zero dropped end syllables).
        assertTrue(stream.send(FloatArray(400) { 0.2f }))
        assertTrue(stream.endInput())
        assertEquals(6, factory.lastSocket.sent.size)
        val tailData = JSONObject(factory.lastSocket.sent[4])
            .getJSONObject("realtimeInput").getJSONObject("audio").getString("data")
        assertEquals(400 * 2, Base64.getDecoder().decode(tailData).size)
        assertTrue(factory.lastSocket.sent[5].contains("activityEnd"))
    }

    @Test
    fun liveSetupTimeoutAndFinishTimeoutFailFastWithDiagnosticCodes() {
        val clockNs = AtomicLong(0L)
        val factory = FakeSocketFactory()
        val options = Gemini.options(Language.English, smart = true, terms = emptyList())
        val session = Gemini.Session("test-key", options, socketFactory = factory, socketUrl = "wss://fake.local/live")

        // Setup timeout when setupComplete never arrives.
        val slowSetup = session.stream(setupTimeoutMs = 3_000L, nowNs = { clockNs.get() }) {}
        assertTrue(slowSetup.send(FloatArray(800) { 0.1f }))
        clockNs.addAndGet(3_100_000_000L)
        assertFalse(slowSetup.send(FloatArray(800) { 0.1f }))
        assertEquals(Gemini.ERR_LIVE_SETUP_TIMEOUT, slowSetup.failCode)
        assertTrue(factory.lastSocket.cancelled.get())

        // Finish timeout when turnComplete hangs.
        val hangingTurn = session.stream(finishTimeoutMs = 80L) {}
        factory.open()
        factory.receive("""{"setupComplete":{}}""")
        assertTrue(hangingTurn.send(FloatArray(800) { 0.2f }))
        val t0 = System.nanoTime()
        assertEquals("", hangingTurn.finish())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected fast finish timeout, took ${elapsedMs}ms", elapsedMs < 1_000L)
        assertEquals(Gemini.ERR_LIVE_FINISH_TIMEOUT, hangingTurn.failCode)
        assertTrue(factory.lastSocket.cancelled.get())
    }

    @Test
    fun ambientTurnsSkipRetriesOnlyOnNoTextOrAnEmptyCompletedTurn() {
        for (empty in listOf(true, false)) {
            val clock = AtomicLong(1_000_000_000L)
            val factory = FakeSocketFactory()
            val stream = Gemini.Session("test", Gemini.options(Language.Auto, true, emptyList()),
                socketFactory = factory).stream(nowNs = clock::get) {}
            factory.open()
            factory.receive("""{"setupComplete":{}}""")
            assertTrue(stream.endInput())
            if (empty) factory.receive("""{"serverContent":{"turnComplete":true}}""")
            clock.addAndGet(Gemini.AMBIENT_WAIT_MS * 1_000_000)
            val out = TranscriptionCascade.run(
                hasLive = true, hasGroq = true, canOffline = { error("Unexpected disk access") },
                isCancelled = { false }, liveFailureCode = { stream.failCode },
                ambientEmptyTurn = { !stream.hasPreview },
                tryLive = { stream.finish(60_000, lowContrast = true).let { it to it } },
                tryGeminiBatch = { error("Unexpected retry") },
                tryGroq = { error("Unexpected retry") }, tryOffline = { error("Unexpected retry") },
                onBatchFailure = { fail("Unexpected retry") },
            )
            assertEquals(CascadeOutcome(), out)
            assertEquals(if (empty) Gemini.ERR_LIVE_EMPTY_RESULT else Gemini.ERR_LIVE_AMBIENT_TIMEOUT,
                stream.failCode)
        }
    }

    @Test
    fun ambientDeadlineProtectsInterimAndLateWordsWithoutCopyingAPreview() {
        for (field in listOf("interimInputTranscription", "inputTranscription")) {
            val clock = AtomicLong(1_000_000_000L)
            val factory = FakeSocketFactory()
            val stream = Gemini.Session("test", Gemini.options(Language.Auto, true, emptyList()),
                socketFactory = factory).stream(nowNs = clock::get) {}
            factory.open()
            factory.receive("""{"setupComplete":{}}""")
            stream.endInput()
            factory.receive("""{"serverContent":{"$field":{"text":"Keep"}}}""")
            clock.addAndGet(1_600_000_000L)
            val final = java.util.concurrent.CompletableFuture.supplyAsync { stream.finish(30_000, true) }
            try {
                final.get(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                fail("Should wait for the final revision")
            } catch (_: java.util.concurrent.TimeoutException) {
                factory.receive("""{"serverContent":{"inputTranscription":{"text":"Keep this."},"turnComplete":true}}""")
            }
            assertEquals("Keep this.", final.get(1, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    @Test
    fun shortStallRetriesOnceFromActivityEndAndIgnoresLateLiveResult() {
        val clock = AtomicLong(1_000_000_000L)
        val factory = FakeSocketFactory()
        val session = Gemini.Session("test-key", Gemini.options(Language.Auto, true, emptyList()), socketFactory = factory)
        val stream = session.stream(nowNs = clock::get) {}
        factory.open()
        factory.receive("""{"setupComplete":{}}""")
        assertTrue(stream.endInput())
        clock.addAndGet(1_500_000_000L)
        var retries = 0
        val out = TranscriptionCascade.run(
            hasLive = true, hasGroq = true, canOffline = { error("Unexpected disk access") },
            isCancelled = { false },
            liveFailureCode = { stream.failCode },
            tryLive = { stream.finish(2_000).let { it to it } },
            tryGeminiBatch = {
                retries++
                assertTrue(factory.lastSocket.cancelled.get())
                factory.receive("""{"serverContent":{"inputTranscription":{"text":"Late"},"turnComplete":true}}""")
                "Hi" to "Hi."
            },
            tryGroq = { error("Unexpected Groq retry") },
            tryOffline = { error("Unexpected offline retry") },
        )
        assertEquals(Gemini.ERR_LIVE_SHORT_TIMEOUT, stream.failCode)
        assertEquals(1, retries)
        assertEquals("Hi.", out.finalText)
    }

    @Test
    fun shortTurnKeepsItsFullBudgetWhenTextArrivesBeforeOrAfterStop() {
        for (beforeStop in listOf(true, false)) {
            val clock = AtomicLong(0L)
            val factory = FakeSocketFactory()
            val session = Gemini.Session("test-key", Gemini.options(Language.Auto, true, emptyList()), socketFactory = factory)
            val stream = session.stream(nowNs = clock::get) {}
            factory.open()
            factory.receive("""{"setupComplete":{}}""")
            if (!beforeStop) assertTrue(stream.endInput())
            factory.receive("""{"serverContent":{"inputTranscription":{"text":"Hi"}}}""")
            if (beforeStop) assertTrue(stream.endInput())
            clock.addAndGet(1_600_000_000L)
            val final = java.util.concurrent.CompletableFuture.supplyAsync { stream.finish(2_000) }
            try {
                final.get(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                fail("A partial should keep the stream open for revisions")
            } catch (_: java.util.concurrent.TimeoutException) {
                factory.receive("""{"serverContent":{"inputTranscription":{"text":"Hi there."},"turnComplete":true}}""")
            }
            assertEquals("Hi there.", final.get(1, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(0, stream.failCode)
        }
    }

    @Test
    fun liveWaitsPastEmptyGenerationCompleteForFinalTurnComplete() {
        val factory = FakeSocketFactory()
        val options = Gemini.options(Language.English, smart = true, terms = emptyList())
        val session = Gemini.Session("test-key", options, socketFactory = factory, socketUrl = "wss://fake.local/live")
        val stream = session.stream(finishTimeoutMs = 500L) {}
        factory.open()
        factory.receive("""{"setupComplete":{}}""")
        assertTrue(stream.send(FloatArray(800) { 0.2f }))
        assertTrue(stream.endInput())

        // Server emits empty generationComplete before final inputTranscription + turnComplete.
        factory.receive("""{"serverContent":{"generationComplete":true}}""")
        factory.receive("""{"serverContent":{"inputTranscription":{"text":"Keep accuracy high."},"turnComplete":true}}""")
        assertEquals("Keep accuracy high.", stream.finish())
        assertEquals(0, stream.failCode)
    }

    @Test
    fun liveCapturesServerAndHttpFailureCodesAndBatchSupportsMp4MimeType() {
        val factory = FakeSocketFactory()
        val options = Gemini.options(Language.English, smart = true, terms = emptyList())
        val session = Gemini.Session("test-key", options, socketFactory = factory, socketUrl = "wss://fake.local/live")

        val s1 = session.stream {}
        factory.open()
        factory.receive("""{"error":{"code":429,"message":"quota"}}""")
        assertEquals(429, s1.failCode)

        val s2 = session.stream {}
        factory.open()
        factory.receive("""{"goAway":{}}""")
        assertEquals(Gemini.ERR_LIVE_GO_AWAY, s2.failCode)

        val s3 = session.stream {}
        factory.fail(503)
        assertEquals(503, s3.failCode)

        // Batch transcribe honors explicit audio/mp4 MIME type for compressed long clips.
        val calls = FakeCallFactory { req, _ ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Long clip."}]}}]}"""
                    .toResponseBody("application/json".toMediaType()))
                .build()
        }
        val batchSession = Gemini.Session("test-key", options, callFactory = calls, baseUrl = "https://fake.local/v1beta/models")
        assertEquals("Long clip.", batchSession.transcribe(byteArrayOf(1, 2, 3, 4), mimeType = "audio/mp4", audioMs = 12_000L))
        val payload = JSONObject(calls.requests[0].second)
        val inline = payload.getJSONArray("contents").getJSONObject(0)
            .getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData")
        assertEquals("audio/mp4", inline.getString("mimeType"))
    }

    @Test
    fun geminiNetworkWarmupUsesUnauthenticatedHeadAndHonorsCooldown() {
        Gemini.resetWarmupForTest()
        val clock = AtomicLong(1_000_000_000L)
        val calls = FakeCallFactory { req, _ ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body("".toResponseBody("text/plain".toMediaType()))
                .build()
        }

        assertTrue(Gemini.warmUpNetwork(calls, "https://fake.local/", { clock.get() }, cooldownMs = 45_000L))
        assertEquals(1, calls.requests.size)
        val (req, body) = calls.requests[0]
        assertEquals("HEAD", req.method)
        assertEquals("", body)
        assertNull(req.header("x-goog-api-key"))

        // Second call inside 45 s cooldown is skipped with zero traffic.
        clock.addAndGet(10_000_000_000L)
        assertFalse(Gemini.warmUpNetwork(calls, "https://fake.local/", { clock.get() }, cooldownMs = 45_000L))
        assertEquals(1, calls.requests.size)

        // After 45 s cooldown elapses, it warms again.
        clock.addAndGet(40_000_000_000L)
        assertTrue(Gemini.warmUpNetwork(calls, "https://fake.local/", { clock.get() }, cooldownMs = 45_000L))
        assertEquals(2, calls.requests.size)
    }
}
