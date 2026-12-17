package com.murmur.app

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeminiTest {
    private fun finalSegment(text: String) =
        JSONObject().put("inputTranscription", JSONObject().put("text", text))

    @Test fun liveSmartReplacesRevisionsAndNeverCommitsInterimText() {
        val turn = Gemini.LiveText(smart = true)
        turn.accept(finalSegment("One two three"))
        turn.accept(JSONObject().put("interimInputTranscription", JSONObject().put("text", "four")))
        assertEquals("One two three", turn.text())
        turn.accept(finalSegment("One, two, three, four."))
        assertEquals("One, two, three, four.", turn.text())
    }

    @Test fun liveExactKeepsAllTwentyNumbersInOrder() {
        val turn = Gemini.LiveText(smart = false)
        for (n in 1..20) turn.accept(finalSegment(" $n"))
        assertEquals((1..20).joinToString(" "), turn.text())
    }

    @Test fun hindiSmartEdit() {
        val options = Gemini.options(Language.Hindi, true, listOf("Murmur"), "Fix me")
        assertEquals("SMART", options.getString("mode"))
        assertEquals("hi-IN", options.getJSONArray("languageCodes").getString(0))
        assertEquals("Murmur", options.getJSONArray("customVocabulary").getString(0))
        assertEquals("Fix me", options.getString("sourceText"))
    }

    @Test fun autoExactExcludesSelection() {
        val options = Gemini.options(Language.Auto, false, emptyList(), "Private text")
        assertEquals("VERBATIM", options.getString("mode"))
        for (key in listOf("languageCodes", "sourceText", "customVocabulary")) assertFalse(options.has(key))
    }

    @Test fun englishVocabularyCap() {
        val options = Gemini.options(Language.English, true, List(1020) { "term$it" })
        assertEquals("en-IN", options.getJSONArray("languageCodes").getString(0))
        assertEquals(1000, options.getJSONArray("customVocabulary").length())
    }

    @Test fun ignoresThoughts() {
        val data = JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"parts":[
            {"text":"Hello"},{"thought":true,"text":"ignore"},{"text":" world!"}]}}]}""")
        assertEquals("Hello world!", Gemini.parse(data))
    }

    @Test fun parseReturnsBlankForCleanNoSpeechStopResponse() {
        assertEquals("", Gemini.parse(JSONObject("""{"candidates":[{"finishReason":"STOP","content":{"role":"model"}}]}""")))
        assertEquals("", Gemini.parse(JSONObject("""{"candidates":[{"finishReason":"STOP"}]}""")))
        assertEquals("", Gemini.parse(JSONObject("""{"candidates":[]}""")))
    }

    @Test(expected = IllegalStateException::class) fun refusesIncompleteTranscript() {
        Gemini.parse(JSONObject("""{"candidates":[{"finishReason":"MAX_TOKENS"}]}"""))
    }

    @Test fun adaptiveTimeoutsScaleWithAudioDurationWithinBounds() {
        assertEquals(8_000L, Gemini.batchTimeoutMs(0L))
        assertEquals(9_000L, Gemini.batchTimeoutMs(4_000L))
        assertEquals(18_000L, Gemini.batchTimeoutMs(40_000L))
        assertEquals(25_000L, Gemini.batchTimeoutMs(180_000L))

        assertEquals(8_000L, Gemini.batchTimeoutMs(0L, fallbackWithGroq = true))
        assertEquals(9_000L, Gemini.batchTimeoutMs(4_000L, fallbackWithGroq = true))
        assertEquals(12_000L, Gemini.batchTimeoutMs(40_000L, fallbackWithGroq = true))
        assertEquals(12_000L, Gemini.batchTimeoutMs(180_000L, fallbackWithGroq = true))

        assertNull(Gemini.shortRetryMs(0L))
        assertEquals(1_500L, Gemini.shortRetryMs(1L))
        assertEquals(1_500L, Gemini.shortRetryMs(3_999L))
        assertNull(Gemini.shortRetryMs(4_000L))
        assertNull(Gemini.shortRetryMs(90_000L))

        assertEquals(3_000L, Gemini.liveFinishTimeoutMs(0L))
        assertEquals(3_200L, Gemini.liveFinishTimeoutMs(3_000L))
        assertEquals(4_000L, Gemini.liveFinishTimeoutMs(15_000L))
        assertEquals(6_000L, Gemini.liveFinishTimeoutMs(90_000L))
    }

    @Test fun blocksPrivateEditors() {
        for (variation in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            assertTrue(protectedField(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or variation, 0))
        }
        assertTrue(protectedField(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0))
        assertTrue(protectedField(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        assertTrue(protectedField(InputType.TYPE_NULL, 0))
        assertFalse(protectedField(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 0))
        assertFalse(protectedField(InputType.TYPE_CLASS_NUMBER, 0))
    }
}
