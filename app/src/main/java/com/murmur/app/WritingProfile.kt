package com.murmur.app

import android.icu.text.Transliterator

internal enum class AppStyle(val label: String) {
    Default("Default"), Smart("Smart"), Chat("Chat"), Exact("Exact");

    fun cleanup(default: CleanupStyle): CleanupStyle = when (this) {
        Default -> default
        Exact -> CleanupStyle.Exact
        Smart, Chat -> CleanupStyle.Smart
    }

    fun format(text: String): String {
        if (this != Chat || text.length !in 2..120 || !text.endsWith('.') ||
            text.dropLast(1).any { it in ".!?\n" } || !text[text.lastIndex - 1].isLetterOrDigit()) return text
        return text.dropLast(1)
    }
}

internal data class WritingProfile(val language: Language, val style: AppStyle, val cleanup: CleanupStyle) {
    fun finish(text: String, edit: Boolean = false): String {
        if (edit || text.isBlank()) return text
        return style.format(if (language == Language.Hinglish) Hinglish.romanize(text) else text)
    }
}

/** Run only on final dictations off the main thread. Leave existing Latin text,
 * numbers, names with accents, URLs and emoji alone. */
internal object Hinglish {
    private val script = Regex("[\u0900-\u0963\u0970-\u097F]+")
    private val spellings = mapOf(
        "मैं" to "main", "में" to "mein", "है" to "hai", "हैं" to "hain", "हूँ" to "hoon",
        "नहीं" to "nahi", "हाँ" to "haan", "भाई" to "bhai", "कल" to "kal", "आज" to "aaj",
        "को" to "ko", "पे" to "pe", "पर" to "par", "और" to "aur", "या" to "ya",
        "ये" to "ye", "वो" to "woh", "कर" to "kar", "क्या" to "kya", "कब" to "kab",
        "देना" to "dena", "रखना" to "rakhna", "ठीक" to "theek", "चलो" to "chalo",
        "मीटिंग" to "meeting", "कॉल" to "call", "मैसेज" to "message", "टाइम" to "time",
    )
    private val latin by lazy {
        runCatching { Transliterator.getInstance("Devanagari-Latin; Latin-ASCII") }.getOrNull()
    }

    fun romanize(text: String): String {
        if (text.none { it in '\u0900'..'\u097F' }) return text
        val result = script.replace(text) { match ->
            val word = match.value
            spellings[word] ?: fallback(word)
        }
        return buildString(result.length) {
            for (c in result) append(when (c) {
                '।' -> '.'
                in '०'..'९' -> '0' + (c - '०')
                else -> c
            })
        }
    }

    private fun fallback(word: String): String {
        val converter = latin ?: return word
        val roman = runCatching { synchronized(converter) { converter.transliterate(word) } }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return word
        return if (word.last() in 'क'..'ह' && roman.length > 2 && roman.endsWith('a')) roman.dropLast(1) else roman
    }
}
