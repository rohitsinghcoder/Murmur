package com.murmur.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ReviewRegressionTest {
    @Test fun editAndDeletionSurviveDiskRewrite() {
        val dir = Files.createTempDirectory("history-test").toFile()
        try {
            val file = dir.resolve("history.jsonl")
            val entry = Dictation(1L, "synthetic", 1L, 2000L, null)
            History.writeSnapshot(file, listOf(entry))
            History.writeSnapshot(file, listOf(entry.copy(text = "updated")))
            assertEquals("updated", JSONObject(file.readText()).getString("text"))
            History.writeSnapshot(file, emptyList())
            assertTrue(file.readText().isEmpty())
            assertFalse(dir.resolve("history.jsonl.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun oversizedSourceIsNeverPartiallySent() {
        assertFalse(Gemini.isOversizedSourceText("a".repeat(65536)))
        val tooLong = "ह".repeat(23000) + " END"
        assertTrue(Gemini.isOversizedSourceText(tooLong))
        assertTrue(runCatching { Gemini.options(Language.Auto, true, emptyList(), tooLong) }.isFailure)
    }

    @Test fun smartClearDoesNotRetainEarlierText() {
        val text = Gemini.LiveText(true)
        text.accept(JSONObject("""{"inputTranscription":{"text":"draft"}}"""))
        text.accept(JSONObject("""{"inputTranscription":{}}"""))
        assertEquals("", text.text())
    }

    @Test fun selfCorrectionsRequireCleanup() {
        for (s in listOf("Tuesday, no, Thursday.", "kal nahi aaj", "कल नहीं आज")) {
            assertFalse(CleanupGate.shouldSkipLlmCleanup(s, CleanupStyle.Smart, Language.English, null, false))
        }
    }

    @Test fun wordsSurviveMixedScripts() {
        val snap = MemorySnapshot(corrections = listOf(CorrectionRule("कल", "आज"), CorrectionRule("can", "may")))
        assertEquals("कला कलम आज can’t", PersonalMemory.applyDeterministic("कला कलम कल can’t", snap))
        assertEquals("caféum", Cleanup.tidy("caféum"))
    }

    @Test fun transientKeyFailureCanRecover() {
        var attempts = 0
        val cache = ApiKeyCache {
            if (++attempts == 1) SecurePrefs.DecryptResult.TransientError
            else SecurePrefs.DecryptResult.Ok("synthetic")
        }
        val stored = "enc:v1:abc:def"
        assertEquals(KeyStatus.Unknown, cache.status("provider", stored))
        assertEquals("", cache.resolve("provider", stored))
        assertEquals(KeyStatus.Failed, cache.status("provider", stored))
        assertEquals("synthetic", cache.resolve("provider", stored))
        assertEquals(KeyStatus.Valid, cache.status("provider", stored))
    }

    @Test fun releaseIsRecordedBeforeTraceIsSavedOnce() {
        val trace = SnapTrace(1, 0, false, 0, 0, 0, 0)
        val rows = mutableListOf<String>()
        trace.expectRelease()
        trace.persistWith { rows.add(it) }
        assertTrue(rows.isEmpty())
        trace.released = 47
        trace.markReleased()
        trace.persistWith { rows.add(it) }
        assertTrue(rows.single().contains(" released=47 "))
    }

    @Test fun repeatedLevelsAdvanceAtFiftyMilliseconds() {
        val window = MeterWindow()
        val levels = mutableListOf<Float>()
        repeat(5) { window.add(FloatArray(320) { 0.5f }) { levels.add(it) } }
        assertEquals(listOf(0.5f, 0.5f), levels)
    }

    @Test fun clipboardRequiresFocusAndAnUnlockedPhone() {
        assertFalse(canCopyAttached(false, false, true, true, "text"))
        assertFalse(canCopyAttached(false, false, false, false, "text"))
        assertTrue(canCopyAttached(false, false, true, false, "text"))
    }
}
