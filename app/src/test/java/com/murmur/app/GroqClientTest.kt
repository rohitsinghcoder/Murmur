package com.murmur.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GroqClientTest {

    @Before
    fun resetCooldowns() {
        GroqClient.clearCooldowns()
    }

    @Test
    fun stripsThinkTagsTranscriptTagsAndWrappingQuotes() {
        val raw = "check github now"
        val modelOut = "<think>fixing capitalization</think>\n\"Check GitHub now.\""
        assertEquals("Check GitHub now.", GroqClient.sanitizeLlmOutput(raw, modelOut))
    }

    @Test
    fun rejectsRunawayAssistantReplies() {
        val raw = "what is the capital of France"
        val badReply = "The capital of France is Paris, which is known for the Eiffel Tower, the Louvre Museum, " +
            "and its rich culinary heritage dating back centuries across European history."
        assertNull(GroqClient.sanitizeLlmOutput(raw, badReply))

        val refusal = "Sure, here is the cleaned transcript: What is the capital of France?"
        assertNull(GroqClient.sanitizeLlmOutput(raw, refusal))
    }

    @Test
    fun keepsValidQuestionCleanup() {
        val raw = "um what is the capital of france"
        val cleaned = "What is the capital of France?"
        assertEquals(cleaned, GroqClient.sanitizeLlmOutput(raw, cleaned))
    }

    @Test
    fun filtersWhisperSilenceHallucinationsWithoutBlockingRealSpeech() {
        assertTrue(GroqClient.isLikelyHallucination("Subtitles by Amara.org", 5_000, 0.2f))
        assertTrue(GroqClient.isLikelyHallucination("Thank you.", 800, 0.01f))
        assertFalse(GroqClient.isLikelyHallucination("Thank you.", 1_800, 0.2f))
        assertFalse(GroqClient.isLikelyHallucination("Going for a walk.", 1_200, 0.1f))
    }

    @Test
    fun cleanupSystemPromptIncludesAppToneCursorFormattingAndMemory() {
        val prompt = GroqClient.buildCleanupSystemPrompt(
            style = CleanupStyle.Smart,
            language = Language.English,
            appName = "WhatsApp",
            beforeCursor = "Let's push this to ",
            memoryContext = "User vocabulary: GitHub, Murmur",
            autoAdaptTone = true,
        )
        assertTrue(prompt.contains("Active app: WhatsApp"))
        assertTrue(prompt.contains("conversational chat tone"))
        assertTrue(prompt.contains("new line"))
        assertTrue(prompt.contains("Let's push this to"))
        assertTrue(prompt.contains("User vocabulary: GitHub, Murmur"))
        assertTrue(prompt.contains("never answer questions"))

        val noTone = GroqClient.buildCleanupSystemPrompt(
            style = CleanupStyle.Smart,
            language = Language.English,
            appName = "WhatsApp",
            beforeCursor = null,
            memoryContext = "",
            autoAdaptTone = false,
        )
        assertFalse(noTone.contains("conversational chat tone"))
        assertFalse(noTone.contains("Active app:"))
    }

    @Test
    fun voiceEditPromptAndSanitizerWorkCleanly() {
        val sys = GroqClient.buildVoiceEditSystemPrompt(
            language = Language.English,
            appName = "Gmail",
            memoryContext = "User vocabulary: Murmur",
        )
        assertTrue(sys.contains("<selected_text>"))
        assertTrue(sys.contains("Active app: Gmail"))
        assertTrue(sys.contains("User vocabulary: Murmur"))

        val selected = "hey can u send the file asap thx"
        assertEquals(
            "Hi, could you please send the file as soon as possible? Thanks!",
            GroqClient.sanitizeVoiceEditOutput(selected, "\"Hi, could you please send the file as soon as possible? Thanks!\""),
        )
        assertNull(GroqClient.sanitizeVoiceEditOutput(selected, "Sure, here is the revised version: Hi..."))
    }

    @Test
    fun rateLimitedModelsMoveBehindHealthyFallbacks() {
        val models = listOf(GroqClient.STT_MODEL_ACCURATE, GroqClient.STT_MODEL_FAST)
        assertEquals(models, GroqClient.prioritizeHealthy(models, { it }, nowMs = 1_000L))

        GroqClient.markRateLimited(GroqClient.STT_MODEL_ACCURATE, retryAfterSec = 30L, nowMs = 1_000L)
        assertEquals(
            listOf(GroqClient.STT_MODEL_FAST, GroqClient.STT_MODEL_ACCURATE),
            GroqClient.prioritizeHealthy(models, { it }, nowMs = 5_000L),
        )
        // Once cooldown expires, primary returns to first position.
        assertEquals(models, GroqClient.prioritizeHealthy(models, { it }, nowMs = 40_000L))
    }
}
