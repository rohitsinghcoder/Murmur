package com.murmur.app

/**
 * Writes spoken numbers the way people type them: "twenty twenty five" → 2025, "fifty
 * percent" → 50%, "three thirty pm" → 3:30 PM, "twenty five dollars" → $25. Small numbers on
 * their own stay words ("one thing", "two of them"), and anything ambiguous is left as spoken.
 *
 * Scans [A-Za-z']+ spans directly with zero-allocation ASCII keyword dispatch so text without
 * spoken numbers allocates zero objects.
 */
object Numbers {
    private val units = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    private val teens = listOf(
        "ten", "eleven", "twelve", "thirteen", "fourteen",
        "fifteen", "sixteen", "seventeen", "eighteen", "nineteen",
    )
    private val tens = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val scales = mapOf("thousand" to 1_000L, "million" to 1_000_000L, "billion" to 1_000_000_000L)

    // The patterns below are matched right after a number with [Regex.matchAt] (first-char gated).
    private val percent = Regex("[ -]?(?:percent|per cent)\\b", RegexOption.IGNORE_CASE)
    private val currency = Regex(" (dollars?|rupees?|euros?)\\b", RegexOption.IGNORE_CASE)
    /** Cents after the currency: "and fifty cents", "and five cents", or a bare "fifty" at the end. */
    private val cents = Regex(
        "( and)? (${(units.drop(1) + teens + tens).joinToString("|")})" +
            "(?:[ -](${units.drop(1).joinToString("|")}))?( cents?)?\\b",
        RegexOption.IGNORE_CASE,
    )
    private val ampm = Regex(" ?([ap])\\.? ?m(?![a-z])(\\.)?", RegexOption.IGNORE_CASE)
    /** "Which one am I?": a bare "am" followed by "I" is the verb. */
    private val amVerb = Regex(" ?am [Ii]\\b")
    /**
     * Without "am" or "pm", "at three thirty" is a time only where the clause ends or a time
     * word follows: "about two thirty people" and "after two twenty runs" are counts.
     */
    private val afterTime = Regex(
        "$|[,.;:?!)]| (?:tomorrow|today|tonight|then|on|in|and|or|sharp|so|I|we|you|he|she|they)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val keepsDigits = Regex(" (?:lakhs?|crores?|o'clock)\\b", RegexOption.IGNORE_CASE)
    private val decadeNext = Regex(
        " (?:twenties|thirties|forties|fifties|sixties|seventies|eighties|nineties|hundreds|thousands|millions)\\b",
        RegexOption.IGNORE_CASE,
    )
    /** An ordinal right after the number: "twenty-first", "one hundred and first", "twenty second". */
    private val ordinalNext = Regex(
        "(?:[ -]+and)?[ -]+(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|" +
            "tenth|eleventh|twelfth|\\w+teenth|\\w+ieth|hundredth|thousandth|millionth|billionth)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val ordinalUnits = mapOf(
        "first" to "1st", "third" to "3rd", "fourth" to "4th", "fifth" to "5th",
        "sixth" to "6th", "seventh" to "7th", "eighth" to "8th", "ninth" to "9th",
    )
    private val timeCues = setOf("at", "by", "around", "till", "until", "from", "after", "before", "about")

    private enum class Kind { None, Unit, Teen, Tens, Hundred, Scale }

    /** One number within a run of number words. */
    private class Num(
        val value: Long,
        val words: Int,
        val decimals: String = "",
        val oh: Boolean = false,
        /** The number ended in "million" or "billion": written "5 million", not 5,000,000. */
        val scale: Pair<String, Long>? = null,
    ) {
        val digit get() = words == 1 && decimals.isEmpty() && value < 10
    }

    private fun isWordChar(c: Char): Boolean =
        c.isSurrogate() || (c != '-' && UnicodeWord.isWordOrJoinerCodePoint(c.code))

    /** Zero-allocation lookup for units (0..9), teens (10..19), tens (20..90); returns -1 if none. */
    private fun smallValue(s: String, start: Int, end: Int): Int {
        val len = end - start
        if (len !in 3..9) return -1
        val c0 = s[start].code or 0x20
        return when (c0) {
            'z'.code -> if (len == 4 && s.regionMatches(start, "zero", 0, 4, true)) 0 else -1
            'o'.code -> if (len == 3 && s.regionMatches(start, "one", 0, 3, true)) 1 else -1
            't'.code -> when (len) {
                3 -> when {
                    s.regionMatches(start, "two", 0, 3, true) -> 2
                    s.regionMatches(start, "ten", 0, 3, true) -> 10
                    else -> -1
                }
                5 -> if (s.regionMatches(start, "three", 0, 5, true)) 3 else -1
                6 -> when {
                    s.regionMatches(start, "twelve", 0, 6, true) -> 12
                    s.regionMatches(start, "twenty", 0, 6, true) -> 20
                    s.regionMatches(start, "thirty", 0, 6, true) -> 30
                    else -> -1
                }
                8 -> if (s.regionMatches(start, "thirteen", 0, 8, true)) 13 else -1
                else -> -1
            }
            'f'.code -> when (len) {
                4 -> when {
                    s.regionMatches(start, "four", 0, 4, true) -> 4
                    s.regionMatches(start, "five", 0, 4, true) -> 5
                    else -> -1
                }
                5 -> when {
                    s.regionMatches(start, "forty", 0, 5, true) -> 40
                    s.regionMatches(start, "fifty", 0, 5, true) -> 50
                    else -> -1
                }
                7 -> if (s.regionMatches(start, "fifteen", 0, 7, true)) 15 else -1
                8 -> if (s.regionMatches(start, "fourteen", 0, 8, true)) 14 else -1
                else -> -1
            }
            's'.code -> when (len) {
                3 -> if (s.regionMatches(start, "six", 0, 3, true)) 6 else -1
                5 -> when {
                    s.regionMatches(start, "seven", 0, 5, true) -> 7
                    s.regionMatches(start, "sixty", 0, 5, true) -> 60
                    else -> -1
                }
                7 -> when {
                    s.regionMatches(start, "sixteen", 0, 7, true) -> 16
                    s.regionMatches(start, "seventy", 0, 7, true) -> 70
                    else -> -1
                }
                9 -> if (s.regionMatches(start, "seventeen", 0, 9, true)) 17 else -1
                else -> -1
            }
            'e'.code -> when (len) {
                5 -> if (s.regionMatches(start, "eight", 0, 5, true)) 8 else -1
                6 -> when {
                    s.regionMatches(start, "eleven", 0, 6, true) -> 11
                    s.regionMatches(start, "eighty", 0, 6, true) -> 80
                    else -> -1
                }
                8 -> if (s.regionMatches(start, "eighteen", 0, 8, true)) 18 else -1
                else -> -1
            }
            'n'.code -> when (len) {
                4 -> if (s.regionMatches(start, "nine", 0, 4, true)) 9 else -1
                6 -> if (s.regionMatches(start, "ninety", 0, 6, true)) 90 else -1
                8 -> if (s.regionMatches(start, "nineteen", 0, 8, true)) 19 else -1
                else -> -1
            }
            else -> -1
        }
    }

    private fun small(w: String): Int? = smallValue(w, 0, w.length).takeIf { it >= 0 }

    private fun isHundred(s: String, start: Int, end: Int): Boolean =
        end - start == 7 && s.regionMatches(start, "hundred", 0, 7, true)

    private fun scaleValue(s: String, start: Int, end: Int): Long {
        val len = end - start
        return when (len) {
            7 -> when {
                s.regionMatches(start, "million", 0, 7, true) -> 1_000_000L
                s.regionMatches(start, "billion", 0, 7, true) -> 1_000_000_000L
                else -> 0L
            }
            8 -> if (s.regionMatches(start, "thousand", 0, 8, true)) 1_000L else 0L
            else -> 0L
        }
    }

    private fun isConnector(s: String, start: Int, end: Int): Boolean = when (end - start) {
        2 -> s.regionMatches(start, "oh", 0, 2, true)
        3 -> s.regionMatches(start, "and", 0, 3, true)
        5 -> s.regionMatches(start, "point", 0, 5, true)
        else -> false
    }

    private fun isNumberWordSpan(s: String, start: Int, end: Int): Boolean =
        smallValue(s, start, end) >= 0 || isHundred(s, start, end) ||
            scaleValue(s, start, end) > 0L || isConnector(s, start, end)

    private fun isSignSpan(s: String, start: Int, end: Int): Boolean = when (end - start) {
        5 -> s.regionMatches(start, "minus", 0, 5, true)
        8 -> s.regionMatches(start, "negative", 0, 8, true)
        else -> false
    }

    private fun isJoinerSpan(text: String, start: Int, end: Int): Boolean {
        if (start >= end) return false
        for (k in start until end) {
            val c = text[k]
            if (c != ' ' && c != '\t' && c != '-') return false
        }
        return true
    }

    private fun allWhitespace(text: String, start: Int, end: Int): Boolean {
        for (k in start until end) if (!text[k].isWhitespace()) return false
        return true
    }

    /** Zero-allocation check for `(?:hundred|thousand|million|billion)(?:[ -]+and)?[ -]+$` right before [at]. */
    private fun hasScaleBefore(text: String, at: Int): Boolean {
        var k = at
        while (k > 0 && (text[k - 1] == ' ' || text[k - 1] == '-')) k--
        if (k == at || k == 0) return false
        // Optional "and" preceded by [ -]+
        if (k >= 4 && text.regionMatches(k - 3, "and", 0, 3, true) &&
            (text[k - 4] == ' ' || text[k - 4] == '-')
        ) {
            var beforeAnd = k - 3
            while (beforeAnd > 0 && (text[beforeAnd - 1] == ' ' || text[beforeAnd - 1] == '-')) beforeAnd--
            if (beforeAnd > 0) {
                var wStart = beforeAnd
                while (wStart > 0 && isWordChar(text[wStart - 1])) wStart--
                if (isHundred(text, wStart, beforeAnd) || scaleValue(text, wStart, beforeAnd) > 0L) return true
            }
        }
        var wStart = k
        while (wStart > 0 && isWordChar(text[wStart - 1])) wStart--
        return isHundred(text, wStart, k) || scaleValue(text, wStart, k) > 0L
    }

    /** A word joined to the previous one by a hyphen, as in "twenty-dollar" or "first-time". */
    private fun hyphenWordAt(text: String, i: Int) = text.getOrNull(i) == '-' && text.getOrNull(i + 1)?.isLetter() == true

    /**
     * Words that can trigger digit formatting for an isolated 0..9 word (percent, currency,
     * AM/PM meridiem, or keepsDigits like o'clock/lakhs/crores).
     */
    private fun isIsolatedDigitSuffixWord(s: String, start: Int, end: Int): Boolean {
        val len = end - start
        if (len !in 1..7) return false
        return when (s[start].code or 0x20) {
            'a'.code -> len == 1 || (len == 2 && (s[start + 1].code or 0x20) == 'm'.code)
            'p'.code -> len == 1 ||
                (len == 2 && (s[start + 1].code or 0x20) == 'm'.code) ||
                (len == 3 && s.regionMatches(start, "per", 0, 3, true)) ||
                (len == 7 && s.regionMatches(start, "percent", 0, 7, true))
            'd'.code -> (len == 6 && s.regionMatches(start, "dollar", 0, 6, true)) ||
                (len == 7 && s.regionMatches(start, "dollars", 0, 7, true))
            'r'.code -> (len == 5 && s.regionMatches(start, "rupee", 0, 5, true)) ||
                (len == 6 && s.regionMatches(start, "rupees", 0, 6, true))
            'e'.code -> (len == 4 && s.regionMatches(start, "euro", 0, 4, true)) ||
                (len == 5 && s.regionMatches(start, "euros", 0, 5, true))
            'l'.code -> (len == 4 && s.regionMatches(start, "lakh", 0, 4, true)) ||
                (len == 5 && s.regionMatches(start, "lakhs", 0, 5, true))
            'c'.code -> (len == 5 && s.regionMatches(start, "crore", 0, 5, true)) ||
                (len == 6 && s.regionMatches(start, "crores", 0, 6, true))
            'o'.code -> len == 7 && s.regionMatches(start, "o'clock", 0, 7, true)
            else -> false
        }
    }

    /**
     * [live] text is still being spoken: a number at its very end may still grow ("one
     * hundred" → "one hundred twenty five"), so it stays words until something follows it.
     * Otherwise the live text would flick through 100, 120, 125 on the way.
     */
    fun format(text: String, live: Boolean = false): String {
        val len = text.length
        if (len < 3) return text

        var out: StringBuilder? = null
        var pos = 0
        var scan = 0

        // Reusable scratch buffers allocated ONLY if a spoken number start word is encountered.
        var runStarts: IntArray? = null
        var runEnds: IntArray? = null
        var runWords: ArrayList<String>? = null

        while (scan < len) {
            // Find next [A-Za-z']+ word starting at or after scan.
            while (scan < len && !isWordChar(text[scan])) scan++
            if (scan >= len) break
            val wStart = scan
            scan++
            while (scan < len && isWordChar(text[scan])) scan++
            val wEnd = scan

            if (wStart < pos) continue
            val firstVal = smallValue(text, wStart, wEnd)
            if (firstVal < 0) continue

            // Fast-skip isolated 0..9 words ("one thing", "two of them", "around five.") with
            // zero allocations when not followed by another number word or unit/time suffix.
            if (firstVal < 10) {
                if (wEnd >= len) continue
                val nextCh = text[wEnd]
                if (nextCh != ' ' && nextCh != '\t' && nextCh != '-') continue
                var k = wEnd
                while (k < len && !isWordChar(text[k])) k++
                if (k >= len || !isJoinerSpan(text, wEnd, k)) continue
                val nwStart = k
                k++
                while (k < len && isWordChar(text[k])) k++
                val nwEnd = k
                if (!isNumberWordSpan(text, nwStart, nwEnd) &&
                    !isIsolatedDigitSuffixWord(text, nwStart, nwEnd)
                ) {
                    continue
                }
            }

            // Lazily allocate scratch arrays on the first spoken number word.
            var starts = runStarts ?: IntArray(16).also { runStarts = it }
            var ends = runEnds ?: IntArray(16).also { runEnds = it }
            val words = runWords ?: ArrayList<String>(16).also { runWords = it }
            words.clear()

            var runCount = 0
            fun pushWord(s: Int, e: Int) {
                if (runCount == starts.size) {
                    starts = starts.copyOf(starts.size * 2).also { runStarts = it }
                    ends = ends.copyOf(ends.size * 2).also { runEnds = it }
                }
                starts[runCount] = s
                ends[runCount] = e
                runCount++
            }
            pushWord(wStart, wEnd)

            // Extend the run of number words joined only by spaces, tabs, or hyphens.
            var nextScan = wEnd
            while (nextScan < len) {
                val gapStart = nextScan
                var k = gapStart
                while (k < len && !isWordChar(text[k])) k++
                if (k >= len || !isJoinerSpan(text, gapStart, k)) break
                val nwStart = k
                k++
                while (k < len && isWordChar(text[k])) k++
                val nwEnd = k
                if (!isNumberWordSpan(text, nwStart, nwEnd)) break
                pushWord(nwStart, nwEnd)
                nextScan = nwEnd
            }

            if (live && allWhitespace(text, ends[runCount - 1], len)) break
            while (runCount > 1 && isConnector(text, starts[runCount - 1], ends[runCount - 1])) {
                runCount--
            }

            for (r in 0 until runCount) {
                words += text.substring(starts[r], ends[r]).lowercase()
            }
            val (items, used) = parse(words)
            val end = ends[used - 1]

            // Find preceding [A-Za-z']+ word separated only by whitespace (zero regex).
            var prevEnd = wStart
            while (prevEnd > 0 && text[prevEnd - 1].isWhitespace()) prevEnd--
            var prevStart = prevEnd
            if (prevEnd > 0 && isWordChar(text[prevEnd - 1])) {
                while (prevStart > 0 && isWordChar(text[prevStart - 1])) prevStart--
            }
            val hasPrevWord = prevStart < prevEnd && allWhitespace(text, prevEnd, wStart)
            val prev = if (hasPrevWord) text.substring(prevStart, prevEnd).lowercase() else null

            val continues = hasScaleBefore(text, wStart)
            val written = if (continues) null else write(items, words[0], prev, text, end)
            if (written != null) {
                val negative = hasPrevWord && isSignSpan(text, prevStart, prevEnd) &&
                    written.first[0].isDigit() && plainWordBefore(text, prevStart)
                val from = if (negative) prevStart else wStart
                val sb = out ?: StringBuilder(len).also { out = it }
                sb.append(text, pos, from)
                if (negative) sb.append('-')
                sb.append(written.first)
                pos = end + written.second
                scan = pos
            } else {
                // Advance past the `used` words of this run (matches `i += used`).
                scan = end
            }
        }

        val sb = out ?: return text
        return sb.append(text, pos, len).toString()
    }

    /** The token before [at] is absent or an ordinal word, not a number or a one-letter variable. */
    private fun plainWordBefore(text: String, at: Int): Boolean {
        var e = at
        while (e > 0 && text[e - 1].isWhitespace()) e--
        var s = e
        while (s > 0 && !text[s - 1].isWhitespace()) s--
        while (e > s) {
            val c = text[e - 1]
            if (c == ',' || c == '.' || c == ';' || c == ':') e-- else break
        }
        val tokLen = e - s
        if (tokLen == 0) return true
        if (tokLen == 1) return false
        for (k in s until e) if (text[k].isDigit()) return false
        return !isNumberWordSpan(text, s, e)
    }

    /**
     * Splits a run like "twenty twenty five" into numbers (20, 25). Stops early at an "and"
     * or "point" that doesn't belong to a number; returns the numbers and words used.
     */
    private fun parse(w: List<String>): Pair<List<Num>, Int> {
        val items = ArrayList<Num>(4)
        var total = 0L
        var cur = 0L
        var last = Kind.None
        var count = 0
        var lastScale = Long.MAX_VALUE
        var scaleWord: String? = null
        fun reset() {
            total = 0; cur = 0; last = Kind.None; count = 0; lastScale = Long.MAX_VALUE; scaleWord = null
        }
        fun close() {
            if (count > 0) {
                val v = total + cur
                val s = scaleWord?.let { it to scales.getValue(it) }?.takeIf { v % it.second == 0L && it.second >= 1_000_000 }
                items += Num(v, count, scale = s)
            }
            reset()
        }

        var i = 0
        loop@ while (i < w.size) {
            val t = w[i]
            when (t) {
                "and" -> {
                    val next = w.getOrNull(i + 1)
                    if ((last == Kind.Hundred || last == Kind.Scale) && next != null && smallValue(next, 0, next.length) >= 0) {
                        count++
                        i++
                        continue@loop
                    }
                    break@loop
                }
                "point" -> {
                    var j = i + 1
                    val digits = StringBuilder(8)
                    while (j < w.size) {
                        val wj = w[j]
                        if (wj == "oh") {
                            digits.append('0')
                            j++
                        } else {
                            val d = smallValue(wj, 0, wj.length)
                            if (d in 0..9) {
                                digits.append(('0'.code + d).toChar())
                                j++
                            } else break
                        }
                    }
                    if (count == 0 || digits.isEmpty()) break@loop
                    val scale = w.getOrNull(j)?.takeIf { (it == "million" || it == "billion") && total == 0L }
                    items += if (scale != null) {
                        val size = scales.getValue(scale)
                        Num(cur * size, count + 2 + digits.length, decimals = digits.toString(), scale = scale to size)
                    } else {
                        Num(total + cur, count + 1 + digits.length, decimals = digits.toString())
                    }
                    reset()
                    i = if (scale != null) j + 1 else j
                    continue@loop
                }
                "oh" -> {
                    close()
                    items += Num(0, 1, oh = true)
                    i++
                    continue@loop
                }
            }
            val v = smallValue(t, 0, t.length)
            val kind = when {
                v < 0 && t == "hundred" -> Kind.Hundred
                v < 0 -> Kind.Scale
                v < 10 -> Kind.Unit
                v < 20 -> Kind.Teen
                else -> Kind.Tens
            }
            val fits = when (kind) {
                Kind.Unit -> if (v == 0) last == Kind.None else (last == Kind.None || last == Kind.Tens || last == Kind.Hundred || last == Kind.Scale)
                Kind.Teen, Kind.Tens -> last == Kind.None || last == Kind.Hundred || last == Kind.Scale
                Kind.Hundred -> (last == Kind.Unit || last == Kind.Teen) && cur in 1..99
                Kind.Scale -> last != Kind.None && cur > 0 && scales.getValue(t) < lastScale
                Kind.None -> false
            }
            if (!fits) {
                if (kind == Kind.Hundred || kind == Kind.Scale) break@loop
                close()
            }
            when (kind) {
                Kind.Hundred -> cur *= 100
                Kind.Scale -> {
                    val s = scales.getValue(t)
                    total += cur * s
                    cur = 0
                    lastScale = s
                    scaleWord = t
                }
                else -> cur += v
            }
            if (kind != Kind.Scale) scaleWord = null
            last = kind
            count++
            i++
        }
        close()
        return items to i
    }

    /**
     * The written form of a run ending at [end] in [text] and how many characters after it
     * were absorbed, or null to keep the words.
     */
    private fun write(items: List<Num>, firstWord: String, prev: String?, text: String, end: Int): Pair<String, Int>? {
        if (items.isEmpty()) return null
        if (prev == "point") return null
        val a = items[0]
        val len = text.length
        val nextCh = if (end < len) text[end] else '\u0000'

        // Ordinals stay words ("one hundred and first", "the twenty second"), except a tens
        // word and an ordinal unit written together: "twenty-first" → 21st.
        if (nextCh == ' ' || nextCh == '-') {
            ordinalNext.matchAt(text, end)?.let {
                val unit = ordinalUnits[it.groupValues[1].lowercase()]
                val tens = a.value % 100 in 20..90 && a.value % 10 == 0L && a.decimals.isEmpty() && a.scale == null
                val compound = hyphenWordAt(text, it.range.last + 1)
                if (unit != null && items.size == 1 && tens && !compound && !it.value.contains("and", ignoreCase = true)) {
                    return "${a.value / 10}$unit" to it.value.length
                }
                return null
            }
        }

        // Years: "nineteen ninety nine", "twenty twenty five", "twenty oh five".
        if ((firstWord == "nineteen" || firstWord == "twenty") && !hyphenWordAt(text, end)) {
            if (items.size == 2 && a.words == 1 && items[1].decimals.isEmpty() && !items[1].oh && items[1].value in 10..99) {
                return "${a.value * 100 + items[1].value}" to 0
            }
            if (items.size == 3 && a.words == 1 && items[1].oh && items[2].digit && items[2].value > 0) {
                return "${a.value * 100 + items[2].value}" to 0
            }
        }
        if (items.size == 2 && a.value == 24L && a.words == 2 && items[1].digit && items[1].value == 7L) {
            return "24/7" to 0
        }

        // Compute percent / currency ONCE and reuse below.
        val pctMatch = if (nextCh == ' ' || nextCh == '-' || nextCh == 'p' || nextCh == 'P') {
            percent.matchAt(text, end)
        } else null
        val curMatch = if (pctMatch == null && nextCh == ' ') {
            currency.matchAt(text, end)
        } else null

        // Times: "three thirty pm", "at ten fifteen", "seven am".
        if (a.words == 1 && a.value in 1..12 && pctMatch == null && curMatch == null) {
            val meridiem = if (nextCh == ' ' || nextCh == 'a' || nextCh == 'A' || nextCh == 'p' || nextCh == 'P') {
                ampm.matchAt(text, end)?.takeIf { amVerb.matchAt(text, end) == null }
            } else null
            val cued = meridiem != null || (prev != null && prev in timeCues && afterTime.matchAt(text, end) != null)
            if (cued) {
                val minutes = when {
                    items.size == 2 && items[1].decimals.isEmpty() && !items[1].oh && items[1].value in 10..59 -> items[1].value
                    items.size == 3 && items[1].oh && items[2].digit && items[2].value > 0 -> items[2].value
                    else -> null
                }
                val suffix = meridiem?.let {
                    val m = " " + it.groupValues[1].uppercase() + "M"
                    var next = it.range.last + 1
                    while (next < len && text[next].isWhitespace()) next++
                    val endsSentence = it.groupValues[2].isNotEmpty() && (next == len || text[next].isUpperCase())
                    (if (endsSentence) "$m." else m) to it.value.length
                }
                if (minutes != null) {
                    val minStr = if (minutes < 10) "0$minutes" else minutes.toString()
                    return "${a.value}:$minStr${suffix?.first.orEmpty()}" to (suffix?.second ?: 0)
                }
                if (items.size == 1 && suffix != null) return "${a.value}${suffix.first}" to suffix.second
            }
        }

        // Spelled-out digits, like a phone number: "nine eight seven six". Not counting ("one two three go").
        if (items.size >= 3) {
            var allDigits = true
            var notCounting = false
            for (k in items.indices) {
                val n = items[k]
                if (!n.digit && !n.oh) {
                    allDigits = false
                    break
                }
                if (n.oh || n.value != k + 1L) notCounting = true
            }
            if (allDigits && notCounting) {
                val sb = StringBuilder(items.size)
                for (n in items) sb.append(n.value)
                return sb.toString() to 0
            }
        }

        if (items.size != 1) return null
        if (nextCh == ' ' && decadeNext.matchAt(text, end) != null) return null
        pctMatch?.let { return "${digits(a)}%" to it.value.length }
        curMatch?.let {
            val symbol = when (it.groupValues[1][0].code or 0x20) {
                'd'.code -> "$"
                'r'.code -> "₹"
                else -> "€"
            }
            val c = if (a.scale == null && a.decimals.isEmpty()) cents(text, it.range.last + 1) else null
            val amount = if (c == null) {
                digits(a)
            } else {
                val cv = c.first
                digits(a) + (if (cv < 10) ".0$cv" else ".$cv")
            }
            return "$symbol$amount" to it.value.length + (c?.second ?: 0)
        }
        if (a.value >= 10 || a.decimals.isNotEmpty() || (nextCh == ' ' && keepsDigits.matchAt(text, end) != null)) {
            return digits(a) to 0
        }
        return null
    }

    /**
     * Cents after "dollars" at [at]: "and fifty cents", "fifty cents", or "fifty" ending the
     * clause ("twenty five dollars fifty"). Returns the cents and the characters they span.
     */
    private fun cents(text: String, at: Int): Pair<Int, Int>? {
        if (at >= text.length || text[at] != ' ') return null
        val m = cents.matchAt(text, at) ?: return null
        val (and, head, unit, word) = m.destructured
        val h = small(head) ?: return null
        if (unit.isNotEmpty() && (h < 20 || h % 10 != 0)) return null
        val value = h + (if (unit.isEmpty()) 0 else small(unit) ?: return null)
        if (value !in 1..99) return null
        val k = m.range.last + 1
        val endsClause = k == text.length || text[k] in ",.;:?!)"
        if (word.isEmpty() && (and.isNotEmpty() || !endsClause)) return null
        return value to m.value.length
    }

    private fun digits(n: Num): String {
        val decimals = if (n.decimals.isNotEmpty()) "." + n.decimals else ""
        n.scale?.let { (word, size) -> return "${grouped(n.value / size)}$decimals $word" }
        return grouped(n.value) + decimals
    }

    // No separators under 10,000, so years and "2500" stay as typed. Zero Formatter overhead.
    private fun grouped(v: Long): String {
        val raw = v.toString()
        if (v < 10_000L) return raw
        val len = raw.length
        val commas = (len - 1) / 3
        val out = CharArray(len + commas)
        var dst = out.size - 1
        var group = 0
        for (i in len - 1 downTo 0) {
            if (group == 3) {
                out[dst--] = ','
                group = 0
            }
            out[dst--] = raw[i]
            group++
        }
        return String(out)
    }
}
