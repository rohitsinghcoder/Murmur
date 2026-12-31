package com.murmur.app

import android.text.InputType
import android.view.inputmethod.EditorInfo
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/**
 * Privacy and session-lifecycle verification using fake network clients and synthetic text/audio.
 * Runs entirely on JVM without network calls or device hardware.
 */
class PrivacyAndLifecycleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeWebSocket(private val req: Request) : WebSocket {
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

    private class FakeWebSocketFactory : WebSocket.Factory {
        lateinit var lastRequest: Request
        lateinit var lastSocket: FakeWebSocket
        lateinit var lastListener: WebSocketListener

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            lastRequest = request
            lastListener = listener
            lastSocket = FakeWebSocket(request)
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

        fun receive(json: String) {
            lastListener.onMessage(lastSocket, json)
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
                if (cancelled.get()) throw IOException("Canceled")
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

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun syntheticSpeech(durationMs: Int = 1000): FloatArray {
        val count = SAMPLE_RATE * durationMs / 1000
        return FloatArray(count) { i -> (0.25 * sin(2.0 * PI * 440.0 * i / SAMPLE_RATE)).toFloat() }
    }

    // ---- Gemini Live end-of-turn & cancellation ----

    @Test
    fun liveEndOfTurnSendsActivityEndOnceAndSuppressesPostStopPartials() {
        val factory = FakeWebSocketFactory()
        val partials = mutableListOf<String>()
        val options = Gemini.options(Language.English, smart = true, terms = listOf("Murmur"))
        val session = Gemini.Session(
            key = "synthetic-test-key",
            options = options,
            socketFactory = factory,
            socketUrl = "wss://fake.local/live",
        )

        val stream = session.stream { partials += it }
        assertEquals("synthetic-test-key", factory.lastRequest.header("x-goog-api-key"))
        assertFalse(factory.lastRequest.url.toString().contains("synthetic-test-key"))

        factory.open()
        assertEquals(1, factory.lastSocket.sent.size)
        val setup = JSONObject(factory.lastSocket.sent[0]).getJSONObject("setup")
        assertTrue(setup.getJSONObject("realtimeInputConfig")
            .getJSONObject("automaticActivityDetection").getBoolean("disabled"))

        factory.receive("""{"setupComplete":{}}""")
        assertEquals("""{"realtimeInput":{"activityStart":{}}}""", factory.lastSocket.sent[1])

        assertTrue(stream.send(FloatArray(320) { 0.1f }))
        factory.receive("""{"serverContent":{"inputTranscription":{"text":"Draft note"}}}""")
        assertEquals(listOf("Draft note"), partials)

        stream.endInput()
        // Calling endInput() a second time (via finish()) must not duplicate activityEnd.
        val activityEndsAfterEndInput = factory.lastSocket.sent.count { it.contains("activityEnd") }
        assertEquals(1, activityEndsAfterEndInput)

        // Late revision after endInput() updates the final result without firing partial UI callbacks.
        factory.receive("""{"serverContent":{"inputTranscription":{"text":"Draft note for demo."},"turnComplete":true}}""")
        assertEquals("Draft note for demo.", stream.finish())
        assertEquals(1, partials.size)
        assertEquals(1, factory.lastSocket.sent.count { it.contains("activityEnd") })
    }

    @Test
    fun livePrematureTurnCompleteReturnsBlankForBatchRetry() {
        val factory = FakeWebSocketFactory()
        val session = Gemini.Session(
            key = "synthetic-test-key",
            options = Gemini.options(Language.English, smart = true, terms = emptyList()),
            socketFactory = factory,
            socketUrl = "wss://fake.local/live",
        )
        val stream = session.stream { }
        factory.open()
        factory.receive("""{"setupComplete":{}}""")
        factory.receive("""{"serverContent":{"inputTranscription":{"text":"Partial"},"turnComplete":true}}""")

        assertEquals("", stream.finish())
    }

    @Test
    fun liveEndInputBeforeSetupCompleteFailsFastWithoutOutOfOrderActivityEnd() {
        val factory = FakeWebSocketFactory()
        val session = Gemini.Session(
            key = "synthetic-test-key",
            options = Gemini.options(Language.English, smart = true, terms = emptyList()),
            socketFactory = factory,
            socketUrl = "wss://fake.local/live",
        )
        val stream = session.stream { }
        factory.open()

        // Finish pressed before setupComplete arrived -> must close immediately and not send activityEnd.
        assertEquals("", stream.finish())
        assertTrue(factory.lastSocket.cancelled.get())
        assertTrue(factory.lastSocket.sent.none { it.contains("activityEnd") })
    }

    @Test
    fun cancelWhileConnectingPreventsSendingVocabularySetupOrAudio() {
        val factory = FakeWebSocketFactory()
        val partials = mutableListOf<String>()
        val options = Gemini.options(Language.English, smart = true, terms = listOf("SyntheticTerm"))
        val session = Gemini.Session(
            key = "synthetic-test-key",
            options = options,
            socketFactory = factory,
            socketUrl = "wss://fake.local/live",
        )

        val stream = session.stream { partials += it }
        session.cancel()
        // Even if onOpen races after cancel(), setup payload must not be sent.
        factory.open()
        assertTrue(factory.lastSocket.sent.isEmpty())
        assertFalse(stream.send(FloatArray(160) { 0.2f }))
        factory.receive("""{"serverContent":{"inputTranscription":{"text":"Late text"}}}""")
        assertTrue(partials.isEmpty())
        assertEquals("", stream.finish())
    }

    @Test
    fun cancelBeforeBatchTranscribeAvoidsNetworkAndErrorsDoNotLeakKey() {
        val calls = FakeCallFactory { req, _ -> jsonResponse(req, 401, """{"error":"bad key"}""") }
        val key = "synthetic-secret-key-999"
        val session = Gemini.Session(
            key = key,
            options = Gemini.options(Language.English, smart = true, terms = emptyList()),
            callFactory = calls,
            baseUrl = "https://fake.local/v1beta/models",
        )

        session.cancel()
        try {
            session.transcribe(AudioEncoder.encodeWav(syntheticSpeech(200)))
            fail("Expected IOException when cancelled")
        } catch (_: IOException) {
            // expected
        }
        assertTrue(calls.requests.isEmpty())

        // Non-cancelled 401 failure returns safe message without exposing the key.
        val activeSession = Gemini.Session(
            key = key,
            options = Gemini.options(Language.English, smart = true, terms = emptyList()),
            callFactory = calls,
            baseUrl = "https://fake.local/v1beta/models",
        )
        try {
            activeSession.transcribe(AudioEncoder.encodeWav(syntheticSpeech(200)))
            fail("Expected Gemini.Failure")
        } catch (e: Gemini.Failure) {
            assertEquals(401, e.status)
            assertFalse(e.message.orEmpty().contains(key))
        }
        assertEquals(1, calls.requests.size)
        val (req, _) = calls.requests[0]
        assertEquals(key, req.header("x-goog-api-key"))
        assertFalse(req.url.toString().contains(key))
    }

    @Test
    fun geminiKeyTestSendsOnlyModelListQueryAndNoAudio() {
        val calls = FakeCallFactory { req, _ ->
            jsonResponse(
                req,
                200,
                """{"models":[{"name":"models/gemini-transcribe-1"},{"name":"models/gemini-transcribe-live-1"}]}""",
            )
        }
        Gemini.test(
            key = "synthetic-check-key",
            live = true,
            callFactory = calls,
            baseUrl = "https://fake.local/v1beta/models",
        )
        assertEquals(1, calls.requests.size)
        val (req, body) = calls.requests[0]
        assertEquals("GET", req.method)
        assertEquals("", body)
        assertEquals("synthetic-check-key", req.header("x-goog-api-key"))
        assertFalse(req.url.toString().contains("synthetic-check-key"))
    }

    @Test
    fun groqCancelHandleDisconnectsInFlightConnectionAndBlocksFurtherAttachments() {
        val disconnected = AtomicBoolean(false)
        val fakeConn = object : HttpURLConnection(URL("https://fake.local")) {
            override fun disconnect() { disconnected.set(true) }
            override fun usingProxy(): Boolean = false
            override fun connect() = Unit
        }
        val handle = GroqClient.CancelHandle()
        handle.attach(fakeConn)
        handle.cancel()

        assertTrue(handle.cancelled)
        assertTrue(disconnected.get())
        try {
            handle.attach(fakeConn)
            fail("Expected CancelledException after cancel")
        } catch (_: GroqClient.CancelledException) {
            // expected
        }
    }

    // ---- Keyboard privacy: password inputs, field switch, cursor move, Voice-Edit drift ----

    @Test
    fun keyboardGuardBlocksFieldSwitchCursorMoveProtectedFieldAndSelectionDrift() {
        val guard = KeyboardSessionGuard()
        val token = guard.startField(initialSelStart = 5, initialSelEnd = 5)
        var selectionReads = 0
        val readDraft = { selectionReads++; "Synthetic draft" }

        // Normal dictation (edit = false) never reads selection on start or commit.
        assertNull(
            guard.readInitialSelection(
                token = token,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = false,
                readSelection = readDraft,
            )
        )
        assertTrue(
            guard.canCommit(
                token = token,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = false,
                expectedSelection = null,
                readSelection = readDraft,
            )
        )
        assertEquals(0, selectionReads)

        // Switching to a password field blocks both initial read and commit with zero reads.
        val passwordBlocked = protectedField(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfo.IME_ACTION_DONE,
        )
        assertTrue(passwordBlocked)
        assertNull(
            guard.readInitialSelection(
                token = token,
                protected = passwordBlocked,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                readSelection = readDraft,
            )
        )
        assertFalse(
            guard.canCommit(
                token = token,
                protected = passwordBlocked,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                expectedSelection = "Synthetic draft",
                readSelection = readDraft,
            )
        )
        assertEquals(0, selectionReads)

        // Connection mismatch or host package mismatch blocks both initial read and commit with zero reads.
        assertNull(
            guard.readInitialSelection(
                token = token,
                protected = false,
                sameConnection = false,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                readSelection = readDraft,
            )
        )
        assertFalse(
            guard.canCommit(
                token = token,
                protected = false,
                sameConnection = false,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                expectedSelection = "Synthetic draft",
                readSelection = readDraft,
            )
        )
        assertNull(
            guard.readInitialSelection(
                token = token,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.other",
                edit = true,
                readSelection = readDraft,
            )
        )
        assertFalse(
            guard.canCommit(
                token = token,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.other",
                edit = true,
                expectedSelection = "Synthetic draft",
                readSelection = readDraft,
            )
        )
        assertEquals(0, selectionReads)

        // No-op cursor update keeps the session alive; moving cursor invalidates it with zero reads.
        assertFalse(guard.updateSelection(5, 5))
        assertTrue(guard.updateSelection(6, 6))
        assertFalse(
            guard.canStart(
                token = token,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
            )
        )
        assertNull(
            guard.readInitialSelection(
                token = token,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                readSelection = readDraft,
            )
        )
        assertFalse(
            guard.canCommit(
                token = token,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                expectedSelection = "Synthetic draft",
                readSelection = readDraft,
            )
        )
        assertEquals(0, selectionReads)

        // Valid Voice-Edit rejects blank initial selection without committing.
        val editToken = guard.startField(0, 15)
        assertNull(
            guard.readInitialSelection(
                token = editToken,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                readSelection = { selectionReads++; "   " },
            )
        )
        assertEquals(1, selectionReads)

        // Valid Voice-Edit reads selection lazily once on start and once on commit.
        assertEquals(
            "Synthetic draft",
            guard.readInitialSelection(
                token = editToken,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                readSelection = readDraft,
            ),
        )
        assertEquals(2, selectionReads)

        assertTrue(
            guard.canCommit(
                token = editToken,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                expectedSelection = "Synthetic draft",
                readSelection = readDraft,
            )
        )
        assertEquals(3, selectionReads)

        assertFalse(
            guard.canCommit(
                token = editToken,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                expectedSelection = "Synthetic draft",
                readSelection = { selectionReads++; "Changed selection" },
            )
        )
        assertEquals(4, selectionReads)

        // Finishing input / closing view invalidates the token with zero further reads.
        guard.invalidate()
        assertFalse(
            guard.canStart(
                token = editToken,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
            )
        )
        assertFalse(
            guard.canCommit(
                token = editToken,
                protected = false,
                sameConnection = true,
                expectedPackage = "com.example.notes",
                currentPackage = "com.example.notes",
                edit = true,
                expectedSelection = "Synthetic draft",
                readSelection = readDraft,
            )
        )
        assertEquals(4, selectionReads)
    }

    // ---- Airplane mode, routing & failed-recording retry cache ----

    @Test
    fun airplaneModeAndOfflineProviderRoutingNeverUseCloud() {
        // Cloud configured + online -> Gemini or Groq
        assertEquals(
            SessionRoute.Gemini,
            chooseSessionRoute(useCloud = true, networkAvailable = true, isGoogle = true, isVoiceEdit = false, modelInstalled = { error("Unexpected disk access") }),
        )
        assertEquals(
            SessionRoute.Groq,
            chooseSessionRoute(useCloud = true, networkAvailable = true, isGoogle = false, isVoiceEdit = false, modelInstalled = { error("Unexpected disk access") }),
        )

        // Airplane mode (networkAvailable = false) with offline model -> local transcription
        assertEquals(
            SessionRoute.OfflineTranscribe,
            chooseSessionRoute(useCloud = true, networkAvailable = false, isGoogle = true, isVoiceEdit = false, modelInstalled = { true }),
        )

        // Airplane mode without offline model -> local capture for retry
        assertEquals(
            SessionRoute.OfflineCaptureForRetry,
            chooseSessionRoute(useCloud = true, networkAvailable = false, isGoogle = true, isVoiceEdit = false, modelInstalled = { false }),
        )

        // Airplane mode + Voice Edit -> rejected immediately, selection untouched
        assertEquals(
            SessionRoute.RejectOfflineVoiceEdit,
            chooseSessionRoute(useCloud = true, networkAvailable = false, isGoogle = true, isVoiceEdit = true, modelInstalled = { true }),
        )

        // Offline provider (useCloud = false) stays local even when network is online
        assertEquals(
            SessionRoute.OfflineTranscribe,
            chooseSessionRoute(useCloud = false, networkAvailable = true, isGoogle = false, isVoiceEdit = false, modelInstalled = { true }),
        )
    }

    @Test
    fun retryQueueProtectsContentsAndDoesNotOverwriteOnSilenceOrKeyFailure() {
        val dir = tmp.newFolder("cache")
        val prep = AudioEncoder.trimAndNormalize(syntheticSpeech(1200))
        val keys = mutableListOf<javax.crypto.SecretKey>()
        val wrap: (javax.crypto.SecretKey) -> String = { keys.add(it); keys.lastIndex.toString() }
        val unwrap: (String) -> javax.crypto.SecretKey = { keys[it.toInt()] }
        assertTrue(RetryQueue.save(dir, prep, 1200, "com.example.notes", Language.Hindi, wrap = wrap))
        val clip = RetryQueue.list(dir).single()
        assertEquals(Language.Hindi, clip.language)
        val payload = RetryQueue.read(dir, clip, unwrap)
        assertEquals("com.example.notes", payload.appPackage)
        assertArrayEquals(AudioEncoder.encodeWav(prep.samples), payload.wav)
        val file = dir.resolve("retries").resolve(clip.id)
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("com.example.notes"))
        assertFalse(RetryQueue.save(dir, prep, 200, null, Language.English, wrap = wrap))
        assertFalse(RetryQueue.save(dir, AudioEncoder.trimAndNormalize(FloatArray(SAMPLE_RATE)),
            1000, null, Language.English, wrap = wrap))
        assertFalse(RetryQueue.save(dir, prep, 1200, null, Language.Hindi) { error("No key") })
        var cancelled = false
        assertFalse(RetryQueue.save(dir, prep, 1200, null, Language.Hindi, { cancelled }) {
            cancelled = true
            "test"
        })
        assertEquals(listOf(clip), RetryQueue.list(dir))
        file.appendBytes(byteArrayOf(1))
        assertTrue(runCatching { RetryQueue.read(dir, clip, unwrap) }.isFailure)
        assertEquals(listOf(clip), RetryQueue.list(dir))
        RetryQueue.remove(dir, clip)
        assertTrue(RetryQueue.list(dir).isEmpty())
    }

    @Test fun retriesSurviveUpgradesAndRemovingOneLeavesItsNeighbors() {
        val dir = tmp.newFolder("legacy")
        val prep = AudioEncoder.trimAndNormalize(syntheticSpeech(1000))
        FailedClipStore.wavFile(dir).writeBytes(AudioEncoder.encodeWav(prep.samples))
        FailedClipStore.metaFile(dir).writeText("""{"audioMs":1000,"appPkg":"notes"}""")
        val legacy = RetryQueue.list(dir).single()
        assertEquals("notes", RetryQueue.read(dir, legacy).appPackage)
        assertTrue(RetryQueue.save(dir, prep, 1000, null, Language.English) { "wrapped" })
        RetryQueue.remove(dir, legacy)
        assertFalse(FailedClipStore.wavFile(dir).exists())
        assertEquals(1, RetryQueue.list(dir).size)
        repeat(6) { assertTrue(RetryQueue.save(dir, prep, 2000L + it, null, Language.Auto) { "wrapped" }) }
        val clips = RetryQueue.list(dir)
        assertEquals(RetryQueue.LIMIT, clips.size)
        assertTrue(clips.any { it.audioMs == 2005L })
        RetryQueue.remove(dir, clips[2])
        assertEquals(clips - clips[2], RetryQueue.list(dir))
    }
}
