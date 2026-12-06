package com.murmur.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroqClientTest {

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
        // Genuine clear "Thank you." spoken loudly or longer clip stays intact!
        assertFalse(GroqClient.isLikelyHallucination("Thank you.", 1_800, 0.2f))
        assertFalse(GroqClient.isLikelyHallucination("Going for a walk.", 1_200, 0.1f))
    }

    @Test
    fun cleanupSystemPromptIncludesAppCursorAndMemory() {
        val prompt = GroqClient.buildCleanupSystemPrompt(
            style = CleanupStyle.Smart,
            language = Language.English,
            appName = "Termux",
            beforeCursor = "Let's push this to ",
            memoryContext = "User vocabulary: GitHub, Murmur",
        )
        assertTrue(prompt.contains("Active app: Termux"))
        assertTrue(prompt.contains("Let's push this to"))
        assertTrue(prompt.contains("User vocabulary: GitHub, Murmur"))
        assertTrue(prompt.contains("never answer questions"))
    }
}
