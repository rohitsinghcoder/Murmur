package com.murmur.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalMemoryTest {

    @Test
    fun learnsMisheardTechWordAndMultiWordPhrase() {
        val orig = "check the code on githib and compare with wisper flow"
        val edited = "check the code on GitHub and compare with Wispr Flow"
        val res = PersonalMemory.extractLearnings(orig, edited)
        assertTrue(res.corrections.contains("githib" to "GitHub"))
        assertTrue(res.corrections.contains("wisper flow" to "Wispr Flow"))
        assertTrue("GitHub" in res.vocab)
        assertTrue("Wispr Flow" in res.vocab)
    }

    @Test
    fun doesNotCreateDangerousRuleForCommonWordHomophone() {
        // Editing "work" -> "walk" must NOT blindly replace every future "work" with "walk".
        val orig = "I am going out for a work now"
        val edited = "I am going out for a walk now"
        val res = PersonalMemory.extractLearnings(orig, edited)
        assertFalse(res.corrections.any { it.first.equals("work", ignoreCase = true) })
    }

    @Test
    fun learnsSpecialCasingFixMidSentenceButIgnoresSentenceStartCap() {
        val mid = PersonalMemory.extractLearnings("push to github using adb", "push to GitHub using ADB")
        assertTrue(mid.corrections.contains("github" to "GitHub"))
        assertTrue(mid.corrections.contains("adb" to "ADB"))

        val start = PersonalMemory.extractLearnings("the test passed", "The test passed")
        assertTrue(start.corrections.isEmpty())
        assertTrue(start.vocab.isEmpty())
    }

    @Test
    fun ignoresCompleteParagraphRewrites() {
        val orig = "one two three four five six seven eight nine ten"
        val edited = "alpha beta gamma delta epsilon zeta eta theta iota kappa"
        val res = PersonalMemory.extractLearnings(orig, edited)
        assertTrue(res.corrections.isEmpty())
        assertTrue(res.vocab.isEmpty())
    }

    @Test
    fun deterministicApplyReplacesLongestFirstAndRestoresCasing() {
        val snap = MemorySnapshot(
            vocab = listOf(VocabEntry("GitHub"), VocabEntry("OnePlus"), VocabEntry("ADB")),
            corrections = listOf(
                CorrectionRule("wisper", "Wispr"),
                CorrectionRule("wisper flow", "Wispr Flow"),
                CorrectionRule("free t", "free tier"),
            ),
        )
        val out = PersonalMemory.applyDeterministic(
            "Using wisper flow on oneplus with github and adb on the free t.",
            snap,
        )
        assertEquals("Using Wispr Flow on OnePlus with GitHub and ADB on the free tier.", out)
    }

    @Test
    fun whisperPromptRespectsBudgetAndIncludesTailContext() {
        val snap = MemorySnapshot(
            vocab = (1..50).map { VocabEntry("CustomTerm$it") },
            corrections = listOf(CorrectionRule("githib", "GitHub")),
        )
        val prompt = PersonalMemory.buildWhisperPrompt(snap, "and then we deploy it to production")
        assertTrue(prompt.length <= 560)
        assertTrue(prompt.startsWith("Vocabulary:"))
        assertTrue(prompt.contains("deploy it to production"))
    }
}
