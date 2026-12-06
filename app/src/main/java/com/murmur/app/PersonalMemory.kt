package com.murmur.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

data class VocabEntry(
    val word: String,
    val autoLearned: Boolean = false,
    val addedAt: Long = System.currentTimeMillis(),
    val hits: Int = 1,
)

data class CorrectionRule(
    val wrong: String,
    val right: String,
    val autoLearned: Boolean = false,
    val addedAt: Long = System.currentTimeMillis(),
    val hits: Int = 1,
)

data class MemorySnapshot(
    val vocab: List<VocabEntry> = emptyList(),
    val corrections: List<CorrectionRule> = emptyList(),
) {
    val isEmpty get() = vocab.isEmpty() && corrections.isEmpty()
    val totalCount get() = vocab.size + corrections.size
}

data class LearnedChange(
    val display: String,
    val isCorrection: Boolean,
    val key: String,
)

/**
 * Personal dictionary & automatic correction memory.
 *
 * - Stores custom words/names/tech terms and `wrong → right` replacement rules on-device.
 * - Feeds learned terms into both Whisper `prompt` biasing and Smart LLM Cleanup context,
 *   and applies deterministic replacements offline too.
 * - Automatically extracts corrections when the user edits a transcript in Murmur or fixes
 *   a misheard word right after dictation in another app.
 */
object PersonalMemory {
    private const val MAX_VOCAB = 400
    private const val MAX_CORRECTIONS = 300
    private const val MAX_AUTO_CHANGES_PER_EDIT = 4

    private val _snapshot = MutableStateFlow(MemorySnapshot())
    val snapshot: StateFlow<MemorySnapshot> = _snapshot

    @Volatile private var loaded = false
    private var readFailed = false
    private val io = Executors.newSingleThreadExecutor()

    private fun file(ctx: Context) = File(ctx.filesDir, "memory.json")

    @Synchronized
    fun load(ctx: Context) {
        if (loaded) return
        val f = file(ctx)
        if (!f.exists()) {
            loaded = true
            return
        }
        val raw = runCatching { f.readText() }.getOrElse {
            readFailed = true
            loaded = true
            return
        }
        val parsed = runCatching { parseJson(raw) }.getOrNull()
        if (parsed != null) {
            _snapshot.value = parsed
        } else {
            readFailed = true
        }
        loaded = true
    }

    @Synchronized
    fun addVocab(ctx: Context, rawWord: String, autoLearned: Boolean = false): Boolean {
        load(ctx)
        val word = rawWord.trim().replace(MULTI_SPACE, " ")
        if (word.length < 2 || word.length > 60) return false
        val now = System.currentTimeMillis()
        val current = _snapshot.value
        val existingIdx = current.vocab.indexOfFirst { it.word.equals(word, ignoreCase = true) }
        val updated = current.vocab.toMutableList()
        if (existingIdx >= 0) {
            val prev = updated[existingIdx]
            updated[existingIdx] = prev.copy(
                word = word,
                autoLearned = prev.autoLearned && autoLearned,
                addedAt = now,
                hits = prev.hits + 1,
            )
        } else {
            updated.add(0, VocabEntry(word = word, autoLearned = autoLearned, addedAt = now, hits = 1))
        }
        val trimmed = updated.sortedByDescending { it.addedAt }.take(MAX_VOCAB)
        _snapshot.value = current.copy(vocab = trimmed)
        save(ctx)
        return existingIdx < 0 || current.vocab[existingIdx].word != word
    }

    /** Adds comma- or newline-separated words/phrases in one go. */
    @Synchronized
    fun addVocabBulk(ctx: Context, input: String): Int {
        var added = 0
        for (part in input.split(',', '\n', ';')) {
            if (addVocab(ctx, part, autoLearned = false)) added++
        }
        return added
    }

    @Synchronized
    fun removeVocab(ctx: Context, word: String) {
        load(ctx)
        val cur = _snapshot.value
        _snapshot.value = cur.copy(vocab = cur.vocab.filterNot { it.word.equals(word, ignoreCase = true) })
        save(ctx)
    }

    @Synchronized
    fun addCorrection(
        ctx: Context,
        rawWrong: String,
        rawRight: String,
        autoLearned: Boolean = false,
    ): Boolean {
        load(ctx)
        val wrong = rawWrong.trim().replace(MULTI_SPACE, " ")
        val right = rawRight.trim().replace(MULTI_SPACE, " ")
        if (wrong.isEmpty() || right.isEmpty() || wrong == right || wrong.length > 60 || right.length > 60) {
            return false
        }
        val now = System.currentTimeMillis()
        val current = _snapshot.value
        val existingIdx = current.corrections.indexOfFirst { it.wrong.equals(wrong, ignoreCase = true) }
        val updated = current.corrections.toMutableList()
        if (existingIdx >= 0) {
            val prev = updated[existingIdx]
            updated[existingIdx] = prev.copy(
                wrong = wrong,
                right = right,
                autoLearned = prev.autoLearned && autoLearned,
                addedAt = now,
                hits = prev.hits + 1,
            )
        } else {
            updated.add(0, CorrectionRule(wrong = wrong, right = right, autoLearned = autoLearned, addedAt = now))
        }
        val trimmed = updated.sortedByDescending { it.addedAt }.take(MAX_CORRECTIONS)
        _snapshot.value = current.copy(corrections = trimmed)
        // Also remember distinctive right-hand words in vocabulary so Whisper hears them natively.
        if (isDistinctiveVocab(right)) {
            addVocab(ctx, right, autoLearned = autoLearned)
        } else {
            save(ctx)
        }
        return existingIdx < 0 || current.corrections[existingIdx].right != right
    }

    @Synchronized
    fun removeCorrection(ctx: Context, wrong: String) {
        load(ctx)
        val cur = _snapshot.value
        _snapshot.value = cur.copy(corrections = cur.corrections.filterNot { it.wrong.equals(wrong, ignoreCase = true) })
        save(ctx)
    }

    @Synchronized
    fun clearAll(ctx: Context) {
        _snapshot.value = MemorySnapshot()
        loaded = true
        readFailed = false
        io.execute { runCatching { file(ctx).delete() } }
    }

    /**
     * Learns vocabulary and safe correction rules from a user edit (`original` → `edited`).
     * Returns what was newly learned so the UI can show a brief confirmation.
     */
    @Synchronized
    fun learnFromEdit(
        ctx: Context,
        original: String,
        edited: String,
        autoLearned: Boolean = true,
    ): List<LearnedChange> {
        load(ctx)
        val extracted = extractLearnings(original, edited)
        if (extracted.corrections.isEmpty() && extracted.vocab.isEmpty()) return emptyList()
        val learned = ArrayList<LearnedChange>()
        for ((wrong, right) in extracted.corrections) {
            if (addCorrection(ctx, wrong, right, autoLearned = autoLearned)) {
                learned += LearnedChange("$wrong → $right", isCorrection = true, key = wrong)
            }
        }
        for (word in extracted.vocab) {
            if (learned.any { it.isCorrection && it.display.endsWith("→ $word") }) continue
            if (addVocab(ctx, word, autoLearned = autoLearned)) {
                learned += LearnedChange(word, isCorrection = false, key = word)
            }
        }
        return learned
    }

    fun applyDeterministic(ctx: Context, text: String): String {
        load(ctx)
        return applyDeterministic(text, _snapshot.value)
    }

    fun whisperPrompt(ctx: Context, tailContext: String? = null): String {
        load(ctx)
        return buildWhisperPrompt(_snapshot.value, tailContext)
    }

    fun llmContext(ctx: Context): String {
        load(ctx)
        return buildLlmMemoryContext(_snapshot.value)
    }

    // ---- Pure functions (unit-testable without Android Context) ----

    data class ExtractedLearnings(
        val corrections: List<Pair<String, String>>,
        val vocab: List<String>,
    )

    /**
     * Diffs [original] vs [edited] at word level and extracts safe correction rules & vocabulary.
     * Guards against corrupting common everyday English words (e.g., editing "work" → "walk"
     * won't create a blind global rule turning every "work" into "walk").
     */
    fun extractLearnings(original: String, edited: String): ExtractedLearnings {
        val origTokens = tokenizeWords(original)
        val editTokens = tokenizeWords(edited)
        if (origTokens.isEmpty() || editTokens.isEmpty()) return ExtractedLearnings(emptyList(), emptyList())
        if (origTokens == editTokens) return ExtractedLearnings(emptyList(), emptyList())
        // Skip huge diffs (user replaced the entire text rather than fixing dictation errors).
        if (origTokens.size > 160 || editTokens.size > 160) return ExtractedLearnings(emptyList(), emptyList())

        val n = origTokens.size
        val m = editTokens.size
        // Exact-case LCS keeps casing-only corrections visible as diff spans!
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (origTokens[i] == editTokens[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }

        // Collect matched anchor index pairs.
        val anchors = ArrayList<Pair<Int, Int>>()
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                origTokens[i] == editTokens[j] -> {
                    anchors += i to j
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> j++
            }
        }
        anchors += n to m

        val corrections = LinkedHashMap<String, String>()
        val vocab = LinkedHashSet<String>()
        var prevI = 0
        var prevJ = 0
        var diffSpans = 0

        for ((ai, aj) in anchors) {
            val origSpan = origTokens.subList(prevI, ai)
            val editSpan = editTokens.subList(prevJ, aj)
            val atSentenceStart = prevI == 0
            prevI = ai + 1
            prevJ = aj + 1

            if (origSpan.isEmpty() && editSpan.isEmpty()) continue
            diffSpans++
            if (diffSpans > MAX_AUTO_CHANGES_PER_EDIT) {
                return ExtractedLearnings(emptyList(), emptyList())
            }
            if (origSpan.isEmpty() || editSpan.isEmpty()) continue
            if (origSpan.size > 3 || editSpan.size > 3) continue

            val wrong = origSpan.joinToString(" ")
            val right = editSpan.joinToString(" ")
            if (wrong == right || right.length > 48) continue

            // Case 1: Casing-only fix ("github" → "GitHub", "adb" → "ADB", "wispr flow" → "Wispr Flow").
            if (wrong.equals(right, ignoreCase = true)) {
                val simpleStartCap = atSentenceStart &&
                    editSpan.size == 1 &&
                    right[0].isUpperCase() &&
                    right.drop(1).all { it.isLowerCase() } &&
                    right.lowercase() in COMMON_WORDS
                if (!simpleStartCap && hasSpecialCasing(right)) {
                    corrections[wrong.lowercase()] = right
                    vocab += right
                }
                continue
            }

            // Case 2: Multi-word substitution ("wisper flow" → "Wispr Flow", "free t" → "free tier").
            if (origSpan.size >= 2 || editSpan.size >= 2) {
                val wrongAllCommon = origSpan.all { it.lowercase() in COMMON_WORDS }
                val rightAllCommon = editSpan.all { it.lowercase() in COMMON_WORDS }
                // Avoid learning ordinary phrasing edits like "in the" → "on the".
                if (wrongAllCommon && rightAllCommon) continue
                // Don't create a single common-word trigger like "in" → "in Claude".
                if (origSpan.size == 1 && origSpan[0].lowercase() in COMMON_WORDS) {
                    if (isDistinctiveVocab(right)) vocab += right
                    continue
                }
                corrections[wrong] = right
                if (isDistinctiveVocab(right)) vocab += right
                continue
            }

            // Case 3: Single-word substitution ("githib" → "GitHub", "work" → "walk").
            val wrongLower = wrong.lowercase()
            if (wrongLower in COMMON_WORDS) {
                // Never blindly replace a normal English word globally; still learn rare/proper targets!
                if (isDistinctiveVocab(right)) vocab += right
            } else {
                corrections[wrong] = right
                if (isDistinctiveVocab(right)) vocab += right
            }
        }

        return ExtractedLearnings(
            corrections = corrections.entries.map { it.key to it.value },
            vocab = vocab.toList(),
        )
    }

    /** Applies deterministic correction rules and distinctive vocabulary casing. */
    fun applyDeterministic(text: String, snap: MemorySnapshot): String {
        if (text.isBlank() || snap.isEmpty) return text
        var out = text

        // Longest phrases first so "wisper flow" matches before "wisper".
        for (rule in snap.corrections.sortedByDescending { it.wrong.length }) {
            val pattern = Regex(
                """(?<![\w'-])${Regex.escape(rule.wrong)}(?![\w'-])""",
                RegexOption.IGNORE_CASE,
            )
            if (!pattern.containsMatchIn(out)) continue
            out = pattern.replace(out) { m ->
                val matched = m.value
                val rep = rule.right
                // Keep sentence-start uppercase when the target itself starts lowercase.
                if (matched.firstOrNull()?.isUpperCase() == true &&
                    rep.firstOrNull()?.isLowerCase() == true &&
                    !hasSpecialCasing(rep) &&
                    isSentenceBoundaryBefore(out, m.range.first)
                ) {
                    rep.replaceFirstChar { it.uppercaseChar() }
                } else {
                    rep
                }
            }
        }

        // Restore exact casing for distinctive vocabulary (GitHub, Wispr Flow, ADB, OnePlus, iPhone).
        for (entry in snap.vocab.sortedByDescending { it.word.length }) {
            if (!hasSpecialCasing(entry.word)) continue
            val pattern = Regex(
                """(?<![\w'-])${Regex.escape(entry.word)}(?![\w'-])""",
                RegexOption.IGNORE_CASE,
            )
            if (pattern.containsMatchIn(out)) {
                out = pattern.replace(out) { entry.word }
            }
        }
        return out
    }

    /** Builds a concise Whisper biasing prompt (<= 550 chars) from personal vocabulary + tail context. */
    fun buildWhisperPrompt(snap: MemorySnapshot, tailContext: String? = null): String {
        val terms = LinkedHashSet<String>()
        snap.vocab
            .sortedWith(compareByDescending<VocabEntry> { it.hits }.thenByDescending { it.addedAt })
            .forEach { terms += it.word }
        snap.corrections
            .sortedWith(compareByDescending<CorrectionRule> { it.hits }.thenByDescending { it.addedAt })
            .forEach { if (it.right.length <= 40) terms += it.right }

        val sb = StringBuilder()
        if (terms.isNotEmpty()) {
            sb.append("Vocabulary: ")
            var first = true
            for (term in terms) {
                val add = if (first) term else ", $term"
                if (sb.length + add.length > 340) break
                sb.append(add)
                first = false
            }
            sb.append('.')
        }
        val tail = tailContext?.trim().orEmpty()
        if (tail.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append(' ')
            val budget = (550 - sb.length).coerceAtLeast(0)
            if (budget > 20) {
                sb.append(if (tail.length <= budget) tail else tail.takeLast(budget).substringAfter(' ', tail.takeLast(budget)))
            }
        }
        return sb.toString().trim()
    }

    /** Formats vocabulary & correction rules cleanly for the LLM Smart Cleanup system prompt. */
    fun buildLlmMemoryContext(snap: MemorySnapshot): String {
        if (snap.isEmpty) return ""
        val lines = ArrayList<String>()
        val topVocab = snap.vocab
            .sortedWith(compareByDescending<VocabEntry> { it.hits }.thenByDescending { it.addedAt })
            .take(40)
            .map { it.word }
        if (topVocab.isNotEmpty()) {
            lines += "User vocabulary (prefer these exact spellings): ${topVocab.joinToString(", ")}"
        }
        val topRules = snap.corrections
            .sortedWith(compareByDescending<CorrectionRule> { it.hits }.thenByDescending { it.addedAt })
            .take(25)
            .map { "\"${it.wrong}\" -> \"${it.right}\"" }
        if (topRules.isNotEmpty()) {
            lines += "Known speech corrections: ${topRules.joinToString("; ")}"
        }
        return lines.joinToString("\n")
    }

    private fun tokenizeWords(text: String): List<String> =
        WORD_TOKEN.findAll(text).map { it.value.trim('\'', '’', '-') }.filter { it.isNotEmpty() }.toList()

    private fun hasSpecialCasing(word: String): Boolean {
        if (word.any { it.isUpperCase() } && word.any { it.isLowerCase() } && word.drop(1).any { it.isUpperCase() }) {
            return true // CamelCase / internal uppercase like GitHub, OnePlus, iPhone, Wispr Flow
        }
        if (word.length >= 2 && word.all { !it.isLetter() || it.isUpperCase() } && word.any { it.isLetter() }) {
            return true // Acronym like ADB, API, NPU, LLM
        }
        // Capitalized proper noun (not a common word) or multi-word capitalized phrase.
        if (word.firstOrNull()?.isUpperCase() == true) {
            val parts = word.split(' ')
            if (parts.size >= 2 && parts.all { it.firstOrNull()?.isUpperCase() == true }) return true
            if (word.lowercase() !in COMMON_WORDS) return true
        }
        return false
    }

    private fun isDistinctiveVocab(phrase: String): Boolean {
        if (phrase.length < 2 || phrase.length > 48) return false
        if (hasSpecialCasing(phrase)) return true
        val parts = phrase.split(' ')
        return parts.any { it.length >= 3 && it.lowercase() !in COMMON_WORDS }
    }

    private fun isSentenceBoundaryBefore(text: String, index: Int): Boolean {
        var k = index - 1
        while (k >= 0 && text[k].isWhitespace()) k--
        return k < 0 || text[k] in ".!?\n"
    }

    private fun save(ctx: Context) {
        if (readFailed) return
        val snap = _snapshot.value
        val payload = toJson(snap)
        io.execute {
            runCatching {
                val f = file(ctx)
                val tmp = File(f.parentFile, f.name + ".tmp")
                FileOutputStream(tmp).use {
                    it.write(payload.toByteArray())
                    it.fd.sync()
                }
                if (!tmp.renameTo(f)) tmp.delete()
            }
        }
    }

    private fun parseJson(raw: String): MemorySnapshot {
        val root = JSONObject(raw)
        val vocabArr = root.optJSONArray("vocab") ?: JSONArray()
        val vocab = ArrayList<VocabEntry>(vocabArr.length())
        for (i in 0 until vocabArr.length()) {
            val o = vocabArr.optJSONObject(i) ?: continue
            val w = o.optString("word").trim()
            if (w.isNotEmpty()) {
                vocab += VocabEntry(
                    word = w,
                    autoLearned = o.optBoolean("auto", false),
                    addedAt = o.optLong("at", 0L),
                    hits = o.optInt("hits", 1).coerceAtLeast(1),
                )
            }
        }
        val corrArr = root.optJSONArray("corrections") ?: JSONArray()
        val corrections = ArrayList<CorrectionRule>(corrArr.length())
        for (i in 0 until corrArr.length()) {
            val o = corrArr.optJSONObject(i) ?: continue
            val wrong = o.optString("wrong").trim()
            val right = o.optString("right").trim()
            if (wrong.isNotEmpty() && right.isNotEmpty()) {
                corrections += CorrectionRule(
                    wrong = wrong,
                    right = right,
                    autoLearned = o.optBoolean("auto", false),
                    addedAt = o.optLong("at", 0L),
                    hits = o.optInt("hits", 1).coerceAtLeast(1),
                )
            }
        }
        return MemorySnapshot(vocab = vocab, corrections = corrections)
    }

    private fun toJson(snap: MemorySnapshot): String {
        val vocabArr = JSONArray()
        for (v in snap.vocab) {
            vocabArr.put(
                JSONObject()
                    .put("word", v.word)
                    .put("auto", v.autoLearned)
                    .put("at", v.addedAt)
                    .put("hits", v.hits)
            )
        }
        val corrArr = JSONArray()
        for (c in snap.corrections) {
            corrArr.put(
                JSONObject()
                    .put("wrong", c.wrong)
                    .put("right", c.right)
                    .put("auto", c.autoLearned)
                    .put("at", c.addedAt)
                    .put("hits", c.hits)
            )
        }
        return JSONObject()
            .put("vocab", vocabArr)
            .put("corrections", corrArr)
            .toString()
    }

    private val MULTI_SPACE = Regex("\\s+")
    private val WORD_TOKEN = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}'’-]*")

    /**
     * Common English words that must NOT become blind single-word find-and-replace triggers
     * (prevents accidental global replacements like "work" → "walk" or "right" → "write").
     */
    private val COMMON_WORDS = setOf(
        "a", "about", "above", "after", "again", "against", "all", "also", "am", "an", "and",
        "any", "are", "aren't", "around", "as", "ask", "at", "away", "back", "bad", "be",
        "because", "been", "before", "being", "below", "best", "better", "between", "big",
        "both", "bring", "build", "but", "buy", "by", "call", "came", "can", "can't", "cannot",
        "change", "check", "close", "code", "come", "could", "couldn't", "day", "days", "did",
        "didn't", "different", "do", "does", "doesn't", "doing", "don't", "done", "down",
        "each", "early", "end", "enough", "even", "ever", "every", "far", "fast", "feel",
        "few", "file", "find", "fine", "first", "five", "fix", "for", "found", "four", "free",
        "from", "full", "get", "getting", "give", "go", "going", "good", "got", "great", "had",
        "hand", "hard", "has", "have", "haven't", "having", "he", "he's", "hear", "help",
        "her", "here", "hi", "high", "him", "his", "home", "hope", "hour", "hours", "house",
        "how", "i", "i'd", "i'll", "i'm", "i've", "idea", "if", "in", "into", "is", "isn't",
        "it", "it's", "its", "just", "keep", "kind", "knew", "know", "last", "late", "later",
        "leave", "left", "less", "let", "let's", "life", "light", "like", "line", "list",
        "little", "live", "long", "look", "lot", "love", "low", "made", "make", "man", "many",
        "may", "maybe", "me", "mean", "meet", "might", "mind", "minute", "minutes", "mode",
        "money", "month", "more", "morning", "most", "move", "much", "must", "my", "name",
        "near", "need", "never", "new", "next", "nice", "night", "no", "not", "note", "nothing",
        "now", "number", "of", "off", "oh", "ok", "okay", "old", "on", "once", "one", "only",
        "open", "or", "order", "other", "our", "out", "over", "own", "page", "part", "pass",
        "pay", "people", "person", "phone", "pick", "place", "plan", "play", "please", "point",
        "post", "pretty", "problem", "put", "quick", "quite", "read", "ready", "real", "really",
        "reason", "remember", "rest", "right", "room", "run", "running", "said", "same", "save",
        "saw", "say", "saying", "second", "see", "seem", "send", "sent", "set", "she", "she's",
        "short", "should", "shouldn't", "show", "side", "since", "six", "small", "so", "some",
        "someone", "something", "sometimes", "soon", "sorry", "sort", "sound", "speak", "start",
        "state", "stay", "still", "stop", "story", "stuff", "such", "sure", "switch", "system",
        "take", "talk", "talking", "tell", "ten", "test", "text", "than", "thank", "thanks",
        "that", "that's", "the", "their", "them", "then", "there", "there's", "these", "they",
        "they're", "thing", "things", "think", "this", "those", "though", "thought", "three",
        "through", "time", "times", "to", "today", "together", "told", "tomorrow", "tonight",
        "too", "took", "top", "try", "trying", "turn", "two", "type", "under", "understand",
        "until", "up", "update", "us", "use", "used", "user", "using", "usually", "very",
        "voice", "wait", "walk", "want", "was", "wasn't", "watch", "water", "way", "we",
        "we'll", "we're", "we've", "week", "well", "went", "were", "what", "what's", "when",
        "where", "which", "while", "who", "whole", "why", "will", "with", "without", "won't",
        "word", "words", "work", "working", "world", "would", "wouldn't", "write", "wrong",
        "yeah", "year", "years", "yes", "yesterday", "yet", "you", "you'd", "you'll", "you're",
        "you've", "young", "your",
    )
}
