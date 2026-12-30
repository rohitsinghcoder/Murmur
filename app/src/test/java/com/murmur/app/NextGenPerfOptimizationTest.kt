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
import okio.ByteString
import okio.Timeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class NextGenPerfOptimizationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun engineCpuProviderSpecWritesKleidiAiAndTransientConfigsWithGracefulFallback() {
        val dir = tmp.newFolder("cpu-model")

        val normalSpec = Engine.cpuProviderSpec(dir, transientFallback = false)
        val normalFile = File(dir, "ort-cpu.config")
        assertEquals("cpu:${normalFile.absolutePath}", normalSpec)
        assertTrue(normalFile.isFile)
        assertEquals(
            "SessionConfig.mlas.disable_kleidiai=1\n" +
                "SessionConfig.session.intra_op.allow_spinning=0\n",
            normalFile.readText(),
        )

        // Second call is idempotent without changing content.
        assertEquals(normalSpec, Engine.cpuProviderSpec(dir, transientFallback = false))

        val transientSpec = Engine.cpuProviderSpec(dir, transientFallback = true)
        val transientFile = File(dir, "ort-cpu-transient.config")
        assertEquals("cpu:${transientFile.absolutePath}", transientSpec)
        assertTrue(transientFile.isFile)
        assertEquals(
            "SessionConfig.mlas.disable_kleidiai=1\n" +
                "SessionConfig.session.intra_op.allow_spinning=0\n" +
                "SessionConfig.session.disable_prepacking=1\n",
            transientFile.readText(),
        )

        // Unwritable path (regular file instead of directory) falls back cleanly to plain "cpu".
        val blockingFile = tmp.newFile("not-a-dir")
        assertEquals("cpu", Engine.cpuProviderSpec(blockingFile, transientFallback = false))
    }

    @Test
    fun engineNpuPerfModeReloadAndIdleUnloadTimer() {
        assertEquals(75_000L, Engine.NPU_IDLE_UNLOAD_MS)

        assertTrue(Engine.shouldReloadNpuForPerfMode(Backend.Npu, currentPerfMode = false, requestedPerfMode = true, activeUsers = 0))
        assertTrue(Engine.shouldReloadNpuForPerfMode(Backend.Npu, currentPerfMode = true, requestedPerfMode = false, activeUsers = 0))
        assertFalse(Engine.shouldReloadNpuForPerfMode(Backend.Npu, currentPerfMode = true, requestedPerfMode = true, activeUsers = 0))
        assertFalse(Engine.shouldReloadNpuForPerfMode(Backend.Npu, currentPerfMode = false, requestedPerfMode = true, activeUsers = 1))
        assertFalse(Engine.shouldReloadNpuForPerfMode(Backend.Cpu, currentPerfMode = false, requestedPerfMode = true, activeUsers = 0))
        assertFalse(Engine.shouldReloadNpuForPerfMode(null, currentPerfMode = false, requestedPerfMode = true, activeUsers = 0))

        // Scheduling and cancelling idle unload when unloaded must be completely safe and invoke nothing.
        val unloaded = AtomicBoolean(false)
        Engine.scheduleIdleUnload(delayMs = 50L) { unloaded.set(true) }
        Engine.cancelIdleUnload()
        Thread.sleep(90L)
        assertFalse(unloaded.get())
    }

    @Test
    fun prefsNpuLoadingSentinelCreatesAndDeletesZeroByteFile() {
        val filesDir = tmp.newFolder("app-files")
        val sentinel = Prefs.npuLoadingSentinel(filesDir)
        assertEquals(".npu_loading", sentinel.name)
        assertFalse(Prefs.isNpuLoadingFile(filesDir))

        Prefs.setNpuLoadingFile(filesDir, true)
        assertTrue(Prefs.isNpuLoadingFile(filesDir))
        assertTrue(sentinel.isFile)
        assertEquals(0L, sentinel.length())

        Prefs.setNpuLoadingFile(filesDir, false)
        assertFalse(Prefs.isNpuLoadingFile(filesDir))
        assertFalse(sentinel.exists())
    }

    @Test
    fun personalMemoryCompactTrieHandlesSingleMultiBinarySearchAndDevanagari() {
        // Construct >12 terms sharing the common prefix "co" so the node upgrades from
        // single-child slot -> compact sorted array (<=8 linear scan) -> binary search (>8).
        val replacements = listOf(
            "coa" to "CoA",
            "cob" to "CoB",
            "coc" to "CoC",
            "cod" to "CoD",
            "coe" to "CoE",
            "cof" to "CoF",
            "cog" to "CoG",
            "coh" to "CoH",
            "coi" to "CoI",
            "coj" to "CoJ",
            "cok" to "CoK",
            "col" to "CoL",
            "com" to "CoM",
            // Multi-word longest-first overlap
            "murmur" to "Murmur",
            "murmur voice" to "Murmur Voice",
            // Single-child deep chain
            "antigravity" to "Antigravity",
            // Mixed Devanagari script
            "कला" to "Kalā",
            "कलम" to "Kalam",
        )
        val snap = MemorySnapshot(
            vocab = listOf(VocabEntry("Antigravity")),
            corrections = replacements.map { (spoken, written) ->
                CorrectionRule(wrong = spoken, right = written)
            },
        )

        val input = "coa cob coc cod coe cof cog coh coi coj cok col com murmur voice and murmur on antigravity कला कलम plain"
        val out = PersonalMemory.applyDeterministic(input, snap)
        assertEquals(
            "CoA CoB CoC CoD CoE CoF CoG CoH CoI CoJ CoK CoL CoM Murmur Voice and Murmur on Antigravity Kalā Kalam plain",
            out,
        )
        // Idempotent when applied twice.
        assertEquals(out, PersonalMemory.applyDeterministic(out, snap))
    }

    @Test
    fun cleanupMissingInputFastRejectAndNumbersIsolatedDigitFastSkip() {
        // Fast-reject path (no "text" substring) + false positives that do contain "text".
        assertFalse(Cleanup.isMissingInputReply("Sounds good, talk soon."))
        assertFalse(Cleanup.isMissingInputReply("Please send me the text message later."))
        assertFalse(Cleanup.isMissingInputReply("Update the text file."))

        // True missing-input replies still caught regardless of case.
        assertTrue(Cleanup.isMissingInputReply("No text was provided to process."))
        assertTrue(Cleanup.isMissingInputReply("PLEASE PROVIDE THE TEXT YOU'D LIKE ME TO WORK ON."))
        assertTrue(Cleanup.isMissingInputReply("You didn't provide any text to transcribe."))

        // Isolated 0..9 English words stay words via fast-skip.
        assertEquals("I have one thing and two of them.", Numbers.format("I have one thing and two of them."))
        assertEquals("Zero chance of nine people arriving in three days.", Numbers.format("Zero chance of nine people arriving in three days."))

        // Small digits followed by formatting cues MUST still format identically.
        assertEquals("I'm at 4%.", Numbers.format("I'm at four percent."))
        assertEquals("$5", Numbers.format("five dollars"))
        assertEquals("I wake up at 7 AM.", Numbers.format("I wake up at seven am."))
        assertEquals("It ends at 9 PM. Then we go.", Numbers.format("It ends at nine p.m. Then we go."))
        assertEquals("5 o'clock", Numbers.format("five o'clock"))
        assertEquals("5 lakhs", Numbers.format("five lakhs"))
        assertEquals("100", Numbers.format("one hundred"))
        assertEquals("1235", Numbers.format("one two three five"))
        assertEquals("Meet at 3:30.", Numbers.format("Meet at three thirty."))
    }

    @Test
    fun cachedDnsSingleFlightDeduplicatesConcurrentLookupsAndRespectsTtl() {
        CachedDns.clearForTest()
        val nowNs = AtomicLong(1_000_000_000L)
        val lookups = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val addr1 = listOf(InetAddress.getByAddress("api.groq.com", byteArrayOf(10, 0, 0, 1)))
        val addr2 = listOf(InetAddress.getByAddress("api.groq.com", byteArrayOf(10, 0, 0, 2)))

        val results = CopyOnWriteArrayList<List<InetAddress>>()
        val done = CountDownLatch(6)
        repeat(6) {
            Thread {
                val res = CachedDns.lookup(
                    hostname = "api.groq.com",
                    resolver = {
                        lookups.incrementAndGet()
                        entered.countDown()
                        release.await(3, TimeUnit.SECONDS)
                        addr1
                    },
                    nowNs = nowNs::get,
                )
                results += res
                done.countDown()
            }.start()
        }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        Thread.sleep(40L)
        release.countDown()
        assertTrue(done.await(3, TimeUnit.SECONDS))

        assertEquals(1, lookups.get())
        assertEquals(6, results.size)
        assertTrue(results.all { it == addr1 })

        // Within 60 s TTL -> cache hit.
        nowNs.addAndGet(30_000_000_000L)
        assertEquals(addr1, CachedDns.lookup("api.groq.com", { lookups.incrementAndGet(); addr2 }, nowNs::get))
        assertEquals(1, lookups.get())

        // Past 60 s TTL -> cache miss & refresh.
        nowNs.addAndGet(31_000_000_000L)
        assertEquals(addr2, CachedDns.lookup("api.groq.com", { lookups.incrementAndGet(); addr2 }, nowNs::get))
        assertEquals(2, lookups.get())

        // Explicit invalidate forces fresh resolution.
        CachedDns.invalidate("api.groq.com")
        assertEquals(addr1, CachedDns.lookup("api.groq.com", { lookups.incrementAndGet(); addr1 }, nowNs::get))
        assertEquals(3, lookups.get())

        // Failure propagates and does not poison inFlight for subsequent retry.
        CachedDns.invalidate("fail.local")
        var threw = false
        try {
            CachedDns.lookup("fail.local", { throw IOException("dns boom") }, nowNs::get)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(addr1, CachedDns.lookup("fail.local", { addr1 }, nowNs::get))
        CachedDns.clearForTest()
    }

    @Test
    fun httpCoreSharesConnectionPoolAndGroqEnablesHttp2Ping() {
        assertSame(HttpCore.connectionPool, Gemini.client.connectionPool)
        assertSame(HttpCore.connectionPool, Gemini.http1WarmupClient.connectionPool)
        assertSame(HttpCore.connectionPool, GroqClient.client.connectionPool)

        assertSame(CachedDns, Gemini.client.dns)
        assertSame(CachedDns, GroqClient.client.dns)

        assertEquals(25_000, GroqClient.client.pingIntervalMillis)
        assertEquals(listOf(Protocol.HTTP_1_1), Gemini.http1WarmupClient.protocols)
    }

    @Test
    fun cleanupGateExpandedCeilingCommasAutoModeAndHinglishSafety() {
        // Exactly 14 words, leading cap, terminal punctuation, 1 comma -> allowed in English and Auto.
        val clean14 = "Thanks for the quick update, I will review the document and reply this afternoon."
        assertEquals(14, clean14.split(' ').size)
        assertTrue(CleanupGate.shouldSkipLlmCleanup(clean14, CleanupStyle.Smart, Language.English, null, false))
        assertTrue(CleanupGate.shouldSkipLlmCleanup(clean14, CleanupStyle.Smart, Language.Auto, null, false))

        // 15 words -> rejected.
        val clean15 = "Thanks for the quick update, I will review the project document and reply this afternoon."
        assertEquals(15, clean15.split(' ').size)
        assertFalse(CleanupGate.shouldSkipLlmCleanup(clean15, CleanupStyle.Smart, Language.English, null, false))

        // >3 words missing leading capital or terminal punctuation -> rejected; <=3 words still allowed.
        assertFalse(CleanupGate.shouldSkipLlmCleanup("on my way right now.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("On my way right now", CleanupStyle.Smart, Language.English, null, false))
        assertTrue(CleanupGate.shouldSkipLlmCleanup("on my way", CleanupStyle.Smart, Language.English, null, false))

        // >=2 commas -> rejected.
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Sure, I can help, thanks.", CleanupStyle.Smart, Language.English, null, false))

        // New edit cues -> rejected.
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Send it today or rather tomorrow.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Make it shorter please.", CleanupStyle.Smart, Language.English, null, false))

        // Spoken numbers -> rejected.
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Call me at five.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("I need twenty minutes.", CleanupStyle.Smart, Language.English, null, false))

        // Hinglish stop-words, Devanagari, and Hindi mode -> always rejected.
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Aaj meeting hai.", CleanupStyle.Smart, Language.Auto, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Kal milte hain.", CleanupStyle.Smart, Language.Auto, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Bhai please send the report.", CleanupStyle.Smart, Language.English, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("ठीक है।", CleanupStyle.Smart, Language.Auto, null, false))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Sounds good.", CleanupStyle.Smart, Language.Hindi, null, false))
    }

    @Test
    fun groqLlmTimeoutAndBoundedFailoverBudget() {
        GroqClient.clearCooldowns()
        assertEquals(1_800L, GroqClient.llmTimeoutMs(0, isVoiceEdit = false))
        assertEquals(1_950L, GroqClient.llmTimeoutMs(50, isVoiceEdit = false))
        assertEquals(4_500L, GroqClient.llmTimeoutMs(2_000, isVoiceEdit = false))
        assertEquals(3_500L, GroqClient.llmTimeoutMs(0, isVoiceEdit = true))
        assertEquals(8_000L, GroqClient.llmTimeoutMs(5_000, isVoiceEdit = true))

        assertEquals(3_450L, GroqClient.llmTotalBudgetMs(1_950L, isVoiceEdit = false))
        assertEquals(5_500L, GroqClient.llmTotalBudgetMs(4_500L, isVoiceEdit = false))
        assertEquals(12_000L, GroqClient.llmTotalBudgetMs(8_000L, isVoiceEdit = true))

        fun fakeCallFactory(onExecute: (Int, Request) -> Response): Call.Factory {
            val idx = AtomicInteger(0)
            return Call.Factory { req ->
                object : Call {
                    override fun request() = req
                    override fun execute(): Response = onExecute(idx.getAndIncrement(), req)
                    override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException()
                    override fun cancel() = Unit
                    override fun isExecuted() = false
                    override fun isCanceled() = false
                    override fun timeout() = Timeout.NONE
                    override fun clone() = this
                }
            }
        }

        // Case A: Slow primary consumes almost the entire non-edit failover budget -> fallback is skipped.
        val slowClock = AtomicLong(10_000L)
        val slowAttempts = AtomicInteger(0)
        val slowFactory = fakeCallFactory { attempt, req ->
            slowAttempts.incrementAndGet()
            // Advance past totalBudgetMs - 750ms
            slowClock.addAndGet(3_100L)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_2)
                .code(500)
                .message("Server Error")
                .body("""{"error":{"message":"slow fault #$attempt"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        var failed = false
        try {
            GroqClient.cleanTranscript(
                raw = "um hello world",
                apiKey = "gsk_test",
                style = CleanupStyle.Smart,
                language = Language.English,
                appName = null,
                beforeCursor = null,
                memoryContext = "",
                callFactory = slowFactory,
                nowMs = slowClock::get,
            )
        } catch (_: GroqClient.HttpException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals("Fallback should be skipped when <750 ms failover budget remains", 1, slowAttempts.get())

        // Case B: Fast primary 500 leaves ample budget -> fallback runs and succeeds.
        val fastClock = AtomicLong(20_000L)
        val fastAttempts = AtomicInteger(0)
        val fastFactory = fakeCallFactory { attempt, req ->
            fastAttempts.incrementAndGet()
            fastClock.addAndGet(300L)
            if (attempt == 0) {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(500)
                    .message("Server Error")
                    .body("""{"error":{"message":"transient"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"choices":[{"finish_reason":"stop","message":{"content":"Hello world."}}]}"""
                            .toResponseBody("application/json".toMediaType()),
                    )
                    .build()
            }
        }
        val res = GroqClient.cleanTranscript(
            raw = "um hello world",
            apiKey = "gsk_test",
            style = CleanupStyle.Smart,
            language = Language.English,
            appName = null,
            beforeCursor = null,
            memoryContext = "",
            callFactory = fastFactory,
            nowMs = fastClock::get,
        )
        assertEquals(2, fastAttempts.get())
        assertEquals("Hello world.", res.text)
        assertEquals(GroqClient.LLM_MODEL_FALLBACK, res.model)
    }

    @Test
    fun geminiLivePoolReplenishmentBypassesCooldownWithThreeSecondFloor() {
        Gemini.resetWarmupForTest()
        val nowNs = AtomicLong(10_000_000_000L)
        val headCalls = AtomicInteger(0)
        val headFactory = Call.Factory { req ->
            object : Call {
                override fun request() = req
                override fun execute(): Response {
                    headCalls.incrementAndGet()
                    return Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("".toResponseBody(null))
                        .build()
                }
                override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException()
                override fun cancel() = Unit
                override fun isExecuted() = false
                override fun isCanceled() = false
                override fun timeout() = Timeout.NONE
                override fun clone() = this
            }
        }

        // Initial warm-up succeeds.
        assertTrue(Gemini.warmUpNetwork(callFactory = headFactory, nowNs = nowNs::get, forLiveWebSocket = true))
        assertEquals(1, headCalls.get())
        assertFalse(Gemini.http1SocketConsumed.get())

        // Unconsumed socket respects normal 45 s cooldown.
        nowNs.addAndGet(5_000_000_000L)
        assertFalse(Gemini.warmUpNetwork(callFactory = headFactory, nowNs = nowNs::get, forLiveWebSocket = true))
        assertEquals(1, headCalls.get())

        // Opening a Live WebSocket marks the pooled HTTP/1.1 socket consumed.
        lateinit var listener: WebSocketListener
        lateinit var ws: WebSocket
        val wsFactory = WebSocket.Factory { req, l ->
            listener = l
            ws = object : WebSocket {
                override fun request() = req
                override fun queueSize() = 0L
                override fun send(text: String) = true
                override fun send(bytes: ByteString) = true
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
            }
            ws
        }
        val stream = Gemini.Stream(
            key = "synthetic",
            options = Gemini.options(Language.English, smart = true, terms = emptyList()),
            partial = {},
            socketFactory = wsFactory,
            socketUrl = "wss://fake.local/live",
        )
        listener.onOpen(
            ws,
            Response.Builder().request(ws.request()).protocol(Protocol.HTTP_1_1).code(101).message("Switching").build(),
        )
        assertTrue(Gemini.http1SocketConsumed.get())
        stream.close()

        // Below 3 s floor (2 s after initial warmup at t=10s -> t=12s) -> still throttled.
        nowNs.set(12_000_000_000L)
        assertFalse(Gemini.warmUpNetwork(callFactory = headFactory, nowNs = nowNs::get, forLiveWebSocket = true))
        assertEquals(1, headCalls.get())

        // Past 3 s floor (4 s after initial warmup -> t=14s, still well inside 45 s) -> replenishes!
        nowNs.set(14_000_000_000L)
        assertTrue(Gemini.warmUpNetwork(callFactory = headFactory, nowNs = nowNs::get, forLiveWebSocket = true))
        assertEquals(2, headCalls.get())
        assertFalse(Gemini.http1SocketConsumed.get())
        Gemini.resetWarmupForTest()
    }

    @Test
    fun geminiStallRetryMsMatrixAndAppendBase64Rfc4648Parity() {
        // Zero/negative audio or finalized partial -> null.
        assertNull(Gemini.stallRetryMs(0L, hasPartial = false, hasInterim = false))
        assertNull(Gemini.stallRetryMs(-5L, hasPartial = false, hasInterim = false))
        assertNull(Gemini.stallRetryMs(2_000L, hasPartial = true, hasInterim = false))
        assertNull(Gemini.stallRetryMs(6_000L, hasPartial = true, hasInterim = true))

        // !hasPartial && !hasInterim -> 1500 ms (<4s) / 2200 ms (>=4s).
        assertEquals(1_500L, Gemini.stallRetryMs(1_500L, hasPartial = false, hasInterim = false))
        assertEquals(1_500L, Gemini.stallRetryMs(3_999L, hasPartial = false, hasInterim = false))
        assertEquals(2_200L, Gemini.stallRetryMs(4_000L, hasPartial = false, hasInterim = false))
        assertEquals(2_200L, Gemini.stallRetryMs(12_000L, hasPartial = false, hasInterim = false))

        // hasInterim && !hasPartial -> 2400 ms (<4s) / null (>=4s).
        assertEquals(2_400L, Gemini.stallRetryMs(1_500L, hasPartial = false, hasInterim = true))
        assertEquals(2_400L, Gemini.stallRetryMs(3_999L, hasPartial = false, hasInterim = true))
        assertNull(Gemini.stallRetryMs(4_000L, hasPartial = false, hasInterim = true))
        assertNull(Gemini.stallRetryMs(12_000L, hasPartial = false, hasInterim = true))

        // Zero-copy pure-Kotlin appendBase64 RFC 4648 bit-for-bit parity vs java.util.Base64.
        val lengths = (0..64).toList() + listOf(256, 3199, 3200, 3201)
        for (len in lengths) {
            val bytes = ByteArray(len) { i -> ((i * 37 + 13) and 0xFF).toByte() }
            val sb = StringBuilder("prefix:")
            Gemini.appendBase64(sb, bytes, len)
            val expected = "prefix:" + Base64.getEncoder().encodeToString(bytes)
            assertEquals("Base64 mismatch for length=$len", expected, sb.toString())
        }

        // Full 0..255 byte alphabet + partial slice length parameter.
        val fullRamp = ByteArray(260) { i -> (i and 0xFF).toByte() }
        val sbSlice = StringBuilder()
        Gemini.appendBase64(sbSlice, fullRamp, 256)
        assertEquals(Base64.getEncoder().encodeToString(fullRamp.copyOf(256)), sbSlice.toString())
    }

    @Test
    fun audioEncoderAdaptiveCompressionAndDictationServiceHelpers() {
        // Adaptive compression threshold: 4 s slow vs 12 s fast.
        assertFalse(AudioEncoder.shouldCompress(SAMPLE_RATE * 4, SAMPLE_RATE, fastUplink = false))
        assertTrue(AudioEncoder.shouldCompress(SAMPLE_RATE * 4 + 1, SAMPLE_RATE, fastUplink = false))
        assertFalse(AudioEncoder.shouldCompress(SAMPLE_RATE * 8, SAMPLE_RATE, fastUplink = true))
        assertFalse(AudioEncoder.shouldCompress(SAMPLE_RATE * 12, SAMPLE_RATE, fastUplink = true))
        assertTrue(AudioEncoder.shouldCompress(SAMPLE_RATE * 12 + 1, SAMPLE_RATE, fastUplink = true))

        // Uplink classifier.
        assertTrue(isFastUplink(hasWifiOrEthernet = true, linkUpstreamBandwidthKbps = 0, isMetered = false))
        assertTrue(isFastUplink(hasWifiOrEthernet = true, linkUpstreamBandwidthKbps = 5_000, isMetered = true))
        assertFalse(isFastUplink(hasWifiOrEthernet = true, linkUpstreamBandwidthKbps = 1_000, isMetered = true))
        assertTrue(isFastUplink(hasWifiOrEthernet = false, linkUpstreamBandwidthKbps = 6_000, isMetered = false))
        assertTrue(isFastUplink(hasWifiOrEthernet = false, linkUpstreamBandwidthKbps = 20_000, isMetered = true))
        assertFalse(isFastUplink(hasWifiOrEthernet = false, linkUpstreamBandwidthKbps = 2_000, isMetered = true))

        // Explicit stop detection & StopTail shortening for all explicit stops.
        assertFalse(isExplicitStop(-1L))
        assertTrue(isExplicitStop(0L))
        assertTrue(isExplicitStop(42_000L))
        assertEquals(0L, StopTail.duration(isExplicitStop(42_000L), 350L))
        assertEquals(StopTail.FULL_MS, StopTail.duration(isExplicitStop(-1L), 350L))

        // Detached partial suppression.
        assertFalse(shouldEmitDetachedPartial(liveDetached = true))
        assertTrue(shouldEmitDetachedPartial(liveDetached = false))

        // OfflineChunkBatcher batches 14 x 20 ms (320 samples) into one 280 ms (4,480-sample) JNI call.
        val batcher = OfflineChunkBatcher()
        val emittedSizes = mutableListOf<Int>()
        val chunk20ms = FloatArray(SAMPLE_RATE / 50) { 0.1f }
        repeat(13) { batcher.add(chunk20ms) { emittedSizes += it.size } }
        assertTrue(emittedSizes.isEmpty())
        batcher.add(chunk20ms) { emittedSizes += it.size }
        assertEquals(listOf(4_480), emittedSizes)

        // Tail flushes remaining buffered samples and becomes empty.
        repeat(3) { batcher.add(chunk20ms) { emittedSizes += it.size } }
        batcher.flush { emittedSizes += it.size }
        batcher.flush { emittedSizes += it.size }
        assertEquals(listOf(4_480, 960), emittedSizes)

        // Large chunk on empty buffer passes straight through without extra copy.
        val big = FloatArray(5_000) { 0.2f }
        var sameRef = false
        batcher.add(big) { sameRef = (it === big) }
        assertTrue(sameRef)
    }

    @Test
    fun callerVerificationCacheSnapBridgeAndInitialSurroundingCache() {
        val cache = CallerVerificationCache(ttlMs = 30_000L)
        val checks = AtomicInteger(0)

        // Positive verification cached for same (pkg, uid) within TTL.
        assertTrue(cache.isVerified("com.murmur.snap", 10123, nowMs = 1_000L) { checks.incrementAndGet(); true })
        assertTrue(cache.isVerified("com.murmur.snap", 10123, nowMs = 15_000L) { checks.incrementAndGet(); true })
        assertEquals(1, checks.get())

        // UID change (e.g. reinstall with different cert) misses immediately.
        assertTrue(cache.isVerified("com.murmur.snap", 10999, nowMs = 16_000L) { checks.incrementAndGet(); true })
        assertEquals(2, checks.get())

        // TTL expiry re-verifies.
        assertTrue(cache.isVerified("com.murmur.snap", 10999, nowMs = 46_001L) { checks.incrementAndGet(); true })
        assertEquals(3, checks.get())

        // Negative verification is NEVER cached.
        cache.invalidate()
        assertFalse(cache.isVerified("com.evil.app", 10555, nowMs = 50_000L) { checks.incrementAndGet(); false })
        assertFalse(cache.isVerified("com.evil.app", 10555, nowMs = 50_100L) { checks.incrementAndGet(); false })
        assertEquals(5, checks.get())

        // SnapBridge skips racing HTTP/1.1 HEAD on launch when Provider.Live.
        assertFalse(SnapBridge.shouldWarmGeminiNetworkOnSnap(Provider.Live, keyOnly = true))
        assertTrue(SnapBridge.shouldWarmGeminiNetworkOnSnap(Provider.Live, keyOnly = false))
        assertTrue(SnapBridge.shouldWarmGeminiNetworkOnSnap(Provider.Gemini, keyOnly = true))
        assertTrue(SnapBridge.shouldWarmGeminiNetworkOnSnap(Provider.Gemini, keyOnly = false))
        assertFalse(SnapBridge.shouldWarmGeminiNetworkOnSnap(Provider.Groq, keyOnly = false))
        assertFalse(SnapBridge.shouldWarmGeminiNetworkOnSnap(Provider.Offline, keyOnly = false))

        // InitialSurroundingCache: capture, one-shot consume, invalidate, null safety.
        val surr = InitialSurroundingCache()
        assertNull(surr.consume())
        surr.capture("Hello ", " world")
        assertEquals("Hello " to " world", surr.consume())
        assertNull(surr.consume())

        surr.capture("Foo", "Bar")
        surr.invalidate()
        assertNull(surr.consume())

        surr.capture("Foo", null)
        assertNull(surr.consume())
    }
}
