package com.murmur.app

import org.junit.Assert.*
import org.junit.Test

class WritingProfileTest {
    @Test fun multilingualDictationNeverFallsBackToEnglishCpu() {
        for (lang in Language.entries) {
            assertFalse(lang.supports(null))
            assertTrue(lang.supports(Backend.Npu))
            assertEquals(lang in listOf(Language.Auto, Language.English), lang.supports(Backend.Cpu))
        }
        assertEquals(SessionRoute.OfflineCaptureForRetry,
            chooseSessionRoute(true, false, true, false) { Language.Hindi.supports(Backend.Cpu) })
    }

    @Test fun hinglishUsesRealRecognitionCodeAndDoesNotTranslate() {
        val options = Gemini.options(Language.Hinglish, true, emptyList())
        assertEquals("hi-IN", options.getJSONArray("languageCodes").getString(0))
        val prompt = GroqClient.buildStaticCleanupSystemPrompt(CleanupStyle.Smart, Language.Hinglish, "")
        assertTrue(prompt.contains("Roman Hinglish"))
        assertFalse(CleanupGate.shouldSkipLlmCleanup("Call me", CleanupStyle.Smart, Language.Hinglish, null, false))
        val p = WritingProfile(Language.Hinglish, AppStyle.Default, CleanupStyle.Smart)
        assertEquals("bhai kal meeting 5:30 pe rakhna aur Rohit ko remind kar dena.",
            p.finish("भाई कल meeting ५:३० पे रखना और Rohit को remind कर देना।"))
        assertEquals("कल Café 🚀", p.finish("कल Café 🚀", edit = true))
        assertEquals("kal Café 🚀", p.finish("कल Café 🚀"))
        assertEquals("https://example.org/1", p.finish("https://example.org/1"))
    }

    @Test fun styleOverridesAreExplicitAndConservative() {
        assertEquals(CleanupStyle.Polish, AppStyle.Default.cleanup(CleanupStyle.Polish))
        assertEquals(CleanupStyle.Exact, AppStyle.Exact.cleanup(CleanupStyle.Smart))
        val profile = WritingProfile(Language.English, AppStyle.Chat, CleanupStyle.Smart)
        assertEquals("See you soon", profile.finish("See you soon."))
        assertEquals("See you soon.", profile.finish("See you soon.", edit = true))
        for (text in listOf("Wait...", "Why?", "Hi. All good.", "U.S.", "a\nb.", ""))
            assertEquals(text, profile.finish(text))
    }

    @Test fun undoRequiresAnUnchangedCollapsedCursorAndEntireInsertion() {
        val last = LastInsertion(2, " hello 👋")
        assertTrue(last.matches(last.end, last.end, StringBuilder(last.text)))
        assertFalse(last.matches(last.end - 1, last.end, last.text))
        assertFalse(last.matches(last.end, last.end, " hello!"))
        assertFalse(last.matches(last.end, last.end, null))
        assertFalse(last.matches(0, 0, last.text))
    }

    @Test fun networkRefreshRequiresConsecutiveLiveSessions() {
        Gemini.shouldRefreshLive(100)
        assertTrue(Gemini.shouldRefreshLive(1_000_000_100))
        assertFalse(Gemini.shouldRefreshLive(32_000_000_100))
    }
}
