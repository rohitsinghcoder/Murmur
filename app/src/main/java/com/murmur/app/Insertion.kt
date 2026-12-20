package com.murmur.app

/**
 * Fits a transcript into the text around the cursor. The model writes every dictation as a
 * sentence of its own ("See you tomorrow."), which reads wrong when it continues one:
 * "Great, See you tomorrow. and more".
 */
object Insertion {
    /** Dictation starting with these attaches to the previous word. */
    private const val NO_SPACE_BEFORE = ".,!?;:)]}'’”"

    /** Text right after these needs no space: brackets, opening quotes, mentions, tags. */
    private const val NO_SPACE_AFTER = "([{“‘@#/"

    /** A sentence ends at these, so the dictation keeps its capital. */
    private const val SENTENCE_END = ".!?…"

    /**
     * Words lowercased when they continue a sentence. Only common words: any other capital
     * may be a name ("John", "London"), which must keep it.
     */
    private val common = setOf(
        "a", "about", "actually", "after", "again", "all", "also", "an", "and", "any", "are",
        "as", "at", "be", "because", "been", "before", "but", "by", "can", "come", "could",
        "did", "do", "does", "don't", "each", "even", "every", "for", "from", "get", "give",
        "go", "going", "got", "had", "has", "have", "he", "her", "here", "him", "his", "how",
        "if", "in", "into", "is", "it", "it's", "its", "just", "know", "let", "let's", "like",
        "make", "maybe", "me", "more", "most", "my", "need", "no", "not", "now", "of", "okay",
        "on", "once", "only", "or", "our", "out", "please", "probably", "really", "said",
        "say", "see", "she", "should", "so", "some", "still", "such", "sure", "take", "tell",
        "than", "thank", "thanks", "that", "that's", "the", "their", "them", "then", "there",
        "there's", "these", "they", "think", "this", "those", "though", "to", "too", "until",
        "up", "us", "very", "want", "was", "we", "we're", "well", "were", "what", "when",
        "where", "which", "while", "who", "why", "will", "with", "would", "yes", "yet", "you",
        "you're", "your",
    )

    /** [text] as it should be inserted between [before] and [after], spaces included. */
    fun fit(before: String, text: String, after: String): String {
        if (text.isEmpty()) return text
        var prevIdx = before.length - 1
        while (prevIdx >= 0 && (before[prevIdx] == ' ' || before[prevIdx] == '\t')) prevIdx--
        val continues = prevIdx >= 0 && before[prevIdx] != '\n' && before[prevIdx] !in SENTENCE_END
        val lowerFirst = continues && shouldLowercaseFirst(text)

        var nextIdx = 0
        while (nextIdx < after.length && (after[nextIdx] == ' ' || after[nextIdx] == '\t')) nextIdx++
        val dropPeriod = nextIdx < after.length && after[nextIdx].isLowerCase() &&
            text[text.length - 1] == '.' && (text.length < 2 || text[text.length - 2] != '.')
        val endLen = if (dropPeriod) text.length - 1 else text.length
        if (endLen == 0) return ""

        val firstChar = if (lowerFirst) text[0].lowercaseChar() else text[0]
        val last = if (before.isNotEmpty()) before[before.length - 1] else null
        val lead = last != null && !last.isWhitespace() && last !in NO_SPACE_AFTER && firstChar !in NO_SPACE_BEFORE
        val trail = after.isNotEmpty() && after[0].isLetterOrDigit()
        if (!lead && !trail && !lowerFirst && !dropPeriod) return text

        val sb = StringBuilder(endLen + (if (lead) 1 else 0) + (if (trail) 1 else 0))
        if (lead) sb.append(' ')
        sb.append(firstChar)
        if (endLen > 1) sb.append(text, 1, endLen)
        if (trail) sb.append(' ')
        return sb.toString()
    }

    private fun shouldLowercaseFirst(text: String): Boolean {
        if (!text[0].isUpperCase()) return false
        var end = 1
        while (end < text.length) {
            val c = text[end]
            if (c.isLetter() || c == '\'' || c == '’') end++ else break
        }
        val word = CharArray(end) { i ->
            val c = text[i]
            if (c == '’') '\'' else c.lowercaseChar()
        }
        return String(word) in common
    }
}
