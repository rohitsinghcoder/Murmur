package com.murmur.app

/**
 * Unicode-aware word boundary and tokenization helpers matching Android ICU `\w` plus
 * combining marks (e.g. Devanagari matras), ZWJ/ZWNJ joiners, curly apostrophes (`’`),
 * and supplementary code points — with an ASCII fast path.
 */
internal object UnicodeWord {
    fun isWordCodePoint(cp: Int): Boolean {
        if (cp < 128) {
            return (cp in 'a'.code..'z'.code) ||
                (cp in 'A'.code..'Z'.code) ||
                (cp in '0'.code..'9'.code) ||
                cp == '_'.code
        }
        if (cp == 0x200C || cp == 0x200D) return true
        if (Character.isLetterOrDigit(cp)) return true
        return when (Character.getType(cp).toByte()) {
            Character.NON_SPACING_MARK,
            Character.COMBINING_SPACING_MARK,
            Character.ENCLOSING_MARK,
            Character.CONNECTOR_PUNCTUATION -> true
            else -> false
        }
    }

    fun isWordOrJoinerCodePoint(cp: Int): Boolean =
        isWordCodePoint(cp) || cp == '\''.code || cp == '’'.code || cp == '-'.code

    fun isWordCharBefore(text: CharSequence, index: Int) =
        index > 0 && isWordCodePoint(Character.codePointBefore(text, index))

    fun isWordCharAt(text: CharSequence, index: Int) =
        index < text.length && isWordCodePoint(Character.codePointAt(text, index))

    fun isWordOrJoinerBefore(text: CharSequence, index: Int) =
        index > 0 && isWordOrJoinerCodePoint(Character.codePointBefore(text, index))

    fun isWordOrJoinerAt(text: CharSequence, index: Int) =
        index < text.length && isWordOrJoinerCodePoint(Character.codePointAt(text, index))
}

/**
 * Tidies a transcript before it is shown or typed: drops hesitation sounds like "um" and "uh".
 * Everything here is a pure function of the recognizer's text, so the live partial and the
 * final transcript are tidied the same way, and tidying twice changes nothing.
 *
 * Uses zero-allocation single-pass character scanners instead of regex passes so clean text
 * returns by reference identity with zero heap allocations.
 */
object Cleanup {
    // Match whole assistant replies only. A longer dictation may quote the error.
    private const val MISSING_INPUT =
        """(?:(?:the user|you) (?:did not|didn't) provide (?:any )?text|no text (?:was|has been) provided)"""
    private const val TASK = """ to (?:process|transcribe|edit)"""
    private const val INPUT_REQUEST =
        """please (?:provide|send|enter) the text (?:that )?you(?: would|'d) like me to (?:work on|process|transcribe|edit)"""
    private val missingInputReply = Regex(
        """$MISSING_INPUT$TASK|$MISSING_INPUT(?:$TASK)? $INPUT_REQUEST|please provide the text you(?: would|'d) like me to work on""",
    )
    private val replySeparator = Regex("""[\s.,!?:;]+""")

    internal fun isMissingInputReply(text: String): Boolean {
        if (text.length !in 20..256) return false
        if (text.indexOf("text", ignoreCase = true) < 0) return false
        val normalized = text.trim { it.isWhitespace() || it in "\"“”" }
            .lowercase().replace('’', '\'').replace(replySeparator, " ").trim()
        return missingInputReply.matches(normalized)
    }

    private fun isRegexSpace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

    private fun isLeadingPunct(c: Char): Boolean = when (c) {
        ',', '.', '?', '!', ';', ':', ' ', '—', '–', '-', '…' -> true
        else -> false
    }

    private fun isCloser(c: Char): Boolean = when (c) {
        ',', '.', ';', ':', '?', '!', ')', ']', '…' -> true
        else -> false
    }

    private fun isOpener(c: Char): Boolean = c == '"' || c == '“' || c == '('
    private fun isPairCloser(c: Char): Boolean = c == '"' || c == '”' || c == ')'

    /**
     * Everything applied to a transcript: fillers and stutters out, "i" as "I", numbers as
     * digits. These rules are English: other languages ([english] false) are left as spoken
     * ("um" is "a" in Portuguese, "er" is "he" in German). [live] text is still being spoken,
     * so a number at its very end stays words until it is finished (see [Numbers.format]).
     */
    fun tidy(text: String, english: Boolean = true, live: Boolean = false): String {
        val normalized = collapseMultiSpace(text)
        return if (!english) normalized else Numbers.format(collapseRepeats(capitalizeI(removeFillers(normalized))), live)
    }

    private fun collapseMultiSpace(text: String): String {
        val len = text.length
        var i = 0
        while (i + 1 < len) {
            val c = text[i]
            if ((c == ' ' || c == '\t') && (text[i + 1] == ' ' || text[i + 1] == '\t')) {
                val sb = StringBuilder(len)
                sb.append(text, 0, i)
                while (i < len) {
                    val ch = text[i]
                    if ((ch == ' ' || ch == '\t') && i + 1 < len && (text[i + 1] == ' ' || text[i + 1] == '\t')) {
                        sb.append(' ')
                        i += 2
                        while (i < len && (text[i] == ' ' || text[i] == '\t')) i++
                    } else {
                        sb.append(ch)
                        i++
                    }
                }
                return sb.toString()
            }
            i++
        }
        return text
    }

    /** A lone lowercase "i", or "i'm", "i'll", "i've", "i'd"; not the "i" in "i.e.". */
    fun capitalizeI(text: String): String {
        val len = text.length
        var idx = text.indexOf('i')
        if (idx < 0) return text
        var chars: CharArray? = null
        while (idx >= 0) {
            val leftOk = idx == 0 || run {
                val p = text[idx - 1]
                !UnicodeWord.isWordCharBefore(text, idx) && p != '\'' && p != '’' && p != '.' && p != '-'
            }
            if (leftOk) {
                val nextIdx = idx + 1
                val rightOk = if (nextIdx == len) {
                    true
                } else {
                    val n = text[nextIdx]
                    when {
                        isRegexSpace(n) || n == ',' || n == ';' || n == ':' || n == '?' || n == '!' || n == ')' || n == '"' -> true
                        n == '.' -> nextIdx + 1 == len || !UnicodeWord.isWordCharAt(text, nextIdx + 1)
                        n == '\'' || n == '’' -> matchIContraction(text, nextIdx + 1, len)
                        else -> false
                    }
                }
                if (rightOk) {
                    val arr = chars ?: text.toCharArray().also { chars = it }
                    arr[idx] = 'I'
                }
            }
            idx = text.indexOf('i', idx + 1)
        }
        return chars?.let(::String) ?: text
    }

    private fun matchIContraction(text: String, pos: Int, len: Int): Boolean {
        if (pos >= len) return false
        return when (text[pos]) {
            'm', 'd' -> pos + 1 == len || !UnicodeWord.isWordCharAt(text, pos + 1)
            'l' -> pos + 1 < len && text[pos + 1] == 'l' && (pos + 2 == len || !UnicodeWord.isWordCharAt(text, pos + 2))
            'v' -> pos + 1 < len && text[pos + 1] == 'e' && (pos + 2 == len || !UnicodeWord.isWordCharAt(text, pos + 2))
            else -> false
        }
    }

    /**
     * A small word said twice, a stutter: "I I think", "the the". Only words that are never
     * meant twice; "that that", "had had" and "so so" can be.
     */
    fun collapseRepeats(text: String): String {
        val len = text.length
        var sb: StringBuilder? = null
        var copied = 0
        var i = 0
        while (i < len) {
            val cp = Character.codePointAt(text, i)
            val step = Character.charCount(cp)
            if (UnicodeWord.isWordOrJoinerCodePoint(cp)) {
                val wStart = i
                i += step
                while (i < len) {
                    val ncp = Character.codePointAt(text, i)
                    if (!UnicodeWord.isWordOrJoinerCodePoint(ncp)) break
                    i += Character.charCount(ncp)
                }
                val wEnd = i
                val wLen = wEnd - wStart
                if (wLen in 1..3 && isStutterWord(text, wStart, wLen)) {
                    var scan = wEnd
                    var lastMatchEnd = wEnd
                    while (scan < len && isRegexSpace(text[scan])) {
                        var wsEnd = scan + 1
                        while (wsEnd < len && isRegexSpace(text[wsEnd])) wsEnd++
                        if (wsEnd + wLen <= len &&
                            text.regionMatches(wsEnd, text, wStart, wLen, ignoreCase = true) &&
                            (wsEnd + wLen == len || !UnicodeWord.isWordOrJoinerAt(text, wsEnd + wLen))
                        ) {
                            lastMatchEnd = wsEnd + wLen
                            scan = lastMatchEnd
                        } else {
                            break
                        }
                    }
                    if (lastMatchEnd > wEnd) {
                        val out = sb ?: StringBuilder(len).also { sb = it }
                        out.append(text, copied, wEnd)
                        copied = lastMatchEnd
                        i = lastMatchEnd
                    }
                }
            } else {
                i += step
            }
        }
        val out = sb ?: return text
        return out.append(text, copied, len).toString()
    }

    private fun isStutterWord(text: String, start: Int, len: Int): Boolean {
        val c0 = text[start].code or 0x20
        return when (len) {
            1 -> c0 == 'i'.code || c0 == 'a'.code
            2 -> {
                val c1 = text[start + 1].code or 0x20
                (c0 == 'a'.code && c1 == 'n'.code) ||
                    (c0 == 't'.code && c1 == 'o'.code) ||
                    (c0 == 'w'.code && c1 == 'e'.code) ||
                    (c0 == 'i'.code && c1 == 't'.code) ||
                    (c0 == 'o'.code && c1 == 'f'.code)
            }
            3 -> {
                val c1 = text[start + 1].code or 0x20
                val c2 = text[start + 2].code or 0x20
                (c0 == 't'.code && c1 == 'h'.code && c2 == 'e'.code) ||
                    (c0 == 'a'.code && c1 == 'n'.code && c2 == 'd'.code)
            }
            else -> false
        }
    }

    private fun hyphenateBackchannels(input: String): String {
        val len = input.length
        var chars: CharArray? = null
        var i = 0
        while (i + 3 < len) {
            val c = input[i]
            if ((c == 'u' || c == 'U' || c == 'm' || c == 'M') &&
                (i == 0 || !UnicodeWord.isWordOrJoinerBefore(input, i))
            ) {
                val c1 = input[i + 1]
                if (input[i + 2] == ' ') {
                    val matched = when {
                        (c == 'u' || c == 'U') && c1 == 'h' -> {
                            (input.regionMatches(i + 3, "huh", 0, 3) && (i + 6 == len || !UnicodeWord.isWordCharAt(input, i + 6))) ||
                                (input.regionMatches(i + 3, "oh", 0, 2) && (i + 5 == len || !UnicodeWord.isWordCharAt(input, i + 5)))
                        }
                        (c == 'm' || c == 'M') && c1 == 'm' -> {
                            if (i + 4 < len && input[i + 3] == 'h' && input[i + 4] == 'm') {
                                var k = i + 5
                                while (k < len && input[k] == 'm') k++
                                k == len || !UnicodeWord.isWordCharAt(input, k)
                            } else false
                        }
                        (c == 'u' || c == 'U') && c1 == 'm' -> {
                            input.regionMatches(i + 3, "hum", 0, 3) && (i + 6 == len || !UnicodeWord.isWordCharAt(input, i + 6))
                        }
                        else -> false
                    }
                    if (matched) {
                        val arr = chars ?: input.toCharArray().also { chars = it }
                        arr[i + 2] = '-'
                        i += 3
                        continue
                    }
                }
            }
            i += if (c.code < 0xD800) 1 else Character.charCount(Character.codePointAt(input, i))
        }
        return chars?.let(::String) ?: input
    }

    /** Matches a filler token starting at [start] (which must already satisfy left boundary). Returns end index or -1. */
    private fun matchFillerWord(text: String, start: Int, len: Int): Int {
        val c0 = text[start]
        var k = start + 1
        val end = when (c0) {
            'u', 'U' -> {
                while (k < len && text[k] == 'u') k++
                val hStart = k
                while (k < len && text[k] == 'h') k++
                val mStart = k
                while (k < len && text[k] == 'm') k++
                if (k > mStart || mStart > hStart) k else -1
            }
            'a', 'A' -> {
                while (k < len && text[k] == 'a') k++
                val hStart = k
                while (k < len && text[k] == 'h') k++
                if (k > hStart) k else -1
            }
            'e', 'E' -> {
                while (k < len && text[k] == 'e') k++
                if (k < len && text[k] == 'r') {
                    k++
                    while (k < len && text[k] == 'm') k++
                    k
                } else -1
            }
            'h', 'H' -> {
                while (k < len && text[k] == 'h') k++
                val mStart = k
                while (k < len && text[k] == 'm') k++
                if (k > mStart) k else -1
            }
            'm', 'M' -> {
                // (?<!\d\s?)[Mm]m+
                if (start >= 1 && Character.isDigit(Character.codePointBefore(text, start))) return -1
                if (start >= 2 && isRegexSpace(text[start - 1]) && Character.isDigit(Character.codePointBefore(text, start - 1))) return -1
                val mStart = k
                while (k < len && text[k] == 'm') k++
                if (k > mStart) k else -1
            }
            else -> -1
        }
        if (end < 0) return -1
        return if (end == len || !UnicodeWord.isWordOrJoinerAt(text, end)) end else -1
    }

    fun removeFillers(input: String): String {
        val text = hyphenateBackchannels(input)
        val len = text.length
        var out: StringBuilder? = null
        var quotes = 0
        var pending = false
        var fillerCapitalized = false
        var pos = 0

        fun putSlice(sb: StringBuilder, start: Int, end: Int) {
            sb.append(text, start, end)
            for (k in start until end) if (text[k] == '"') quotes++
        }

        fun appendSlice(sb: StringBuilder, segStart: Int, segEnd: Int) {
            if (!pending) {
                putSlice(sb, segStart, segEnd)
                return
            }
            val before = if (sb.isNotEmpty()) sb[sb.length - 1] else null
            val insideQuote = before == '"' && quotes % 2 == 1
            val opensClause = before == null || before == '(' || before == '“' || insideQuote
            val startsSentence = before == null || before == '.' || before == '?' || before == '!'
            var s = segStart
            if (opensClause || startsSentence) {
                while (s < segEnd && isLeadingPunct(text[s])) s++
            } else {
                while (s < segEnd && text[s].isWhitespace()) s++
            }
            if (s >= segEnd) return
            pending = false
            val firstChar = text[s]
            val camelCase = s + 1 < segEnd && text[s + 1].isUpperCase()
            val capitalizeFirst = (startsSentence || (opensClause && fillerCapitalized)) && !camelCase
            val outFirst = if (capitalizeFirst && !firstChar.isSurrogate()) firstChar.uppercaseChar() else firstChar
            val closesQuote = outFirst == '"' && quotes % 2 == 1
            if (!opensClause && !isCloser(outFirst) && outFirst != '”' && !closesQuote) {
                sb.append(' ')
            }
            sb.append(outFirst)
            if (outFirst == '"') quotes++
            if (s + 1 < segEnd) putSlice(sb, s + 1, segEnd)
        }

        var i = 0
        while (i < len) {
            val c = text[i]
            if ((c == 'u' || c == 'U' || c == 'a' || c == 'A' || c == 'e' || c == 'E' ||
                    c == 'h' || c == 'H' || c == 'm' || c == 'M') &&
                (i == 0 || !UnicodeWord.isWordOrJoinerBefore(text, i))
            ) {
                val wEnd = matchFillerWord(text, i, len)
                if (wEnd > 0) {
                    // Expand backwards over ,?\s* clamped at pos
                    var mStart = i
                    while (mStart > pos && isRegexSpace(text[mStart - 1])) mStart--
                    if (mStart > pos && text[mStart - 1] == ',') mStart--
                    // Expand forwards over (?:,|\s*[—–])?
                    var mEnd = wEnd
                    if (mEnd < len && text[mEnd] == ',') {
                        mEnd++
                    } else {
                        var k = mEnd
                        while (k < len && isRegexSpace(text[k])) k++
                        if (k < len && (text[k] == '—' || text[k] == '–')) mEnd = k + 1
                    }

                    // A filler alone in quotes or brackets ("um", (uh)) is being talked about: keep it.
                    val quoted = i > 0 && isOpener(text[i - 1]) && mEnd < len && isPairCloser(text[mEnd])
                    if (!quoted) {
                        val sb = out ?: StringBuilder(len).also { out = it }
                        appendSlice(sb, pos, mStart)
                        if (!pending) {
                            while (sb.isNotEmpty() && sb[sb.length - 1].isWhitespace()) {
                                sb.setLength(sb.length - 1)
                            }
                            pending = true
                            fillerCapitalized = c.isUpperCase()
                        }
                        pos = mEnd
                        i = mEnd
                        continue
                    } else {
                        i = mEnd
                        continue
                    }
                }
            }
            i += if (c.code < 0xD800) 1 else Character.charCount(Character.codePointAt(text, i))
        }

        val sb = out ?: return text
        appendSlice(sb, pos, len)
        return sb.toString()
    }
}
