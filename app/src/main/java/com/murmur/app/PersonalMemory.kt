package com.murmur.app

import android.content.Context
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
 * - Uses a cached two-phase boundary-anchored character Trie ([CompiledMemoryIndex]) keyed on
 *   [MemorySnapshot] identity so [applyDeterministic], [buildWhisperPrompt], and
 *   [buildLlmMemoryContext] run in O(N)/O(1) with zero regex compilation on the hot path.
 */
object PersonalMemory {
    private const val MAX_VOCAB = 400
    private const val MAX_CORRECTIONS = 300
    private const val MAX_AUTO_CHANGES_PER_EDIT = 4
    private const val MAX_GEMINI_VOCAB = 120

    private val _snapshot = MutableStateFlow(MemorySnapshot())
    val snapshot: StateFlow<MemorySnapshot> = _snapshot

    @Volatile private var loaded = false
    @Volatile private var readFailed = false
    private val saveScheduled = AtomicBoolean(false)
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            r.run()
        }, "murmur-memory-io").apply { isDaemon = true }
    }

    // ---- Cached Trie + Prompt Index (rebuilt once per MemorySnapshot mutation) ----

    /**
     * Compact character Trie node: child nodes store 0 children with zero arrays, 1 child inline
     * in [singleChar]+[singleChild], and upgrade at >=2 children to compact sorted
     * parallel arrays ([keys] + [children]). Only the root needs a 128-slot ASCII lookup table.
     */
    private open class TrieNode<T> {
        var value: T? = null
        private var singleChar: Char = '\u0000'
        private var singleChild: TrieNode<T>? = null
        private var keys: CharArray? = null
        private var children: Array<TrieNode<T>?>? = null

        open fun child(c: Char): TrieNode<T>? {
            val lc = lowerFast(c)
            val sc = singleChild
            if (sc != null) return if (lc == singleChar) sc else null
            val ks = keys ?: return null
            val cs = children ?: return null
            val n = ks.size
            if (n <= 8) {
                for (i in 0 until n) {
                    val k = ks[i]
                    if (k == lc) return cs[i]
                    if (k > lc) return null
                }
                return null
            }
            var lo = 0
            var hi = n - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val k = ks[mid]
                when {
                    k < lc -> lo = mid + 1
                    k > lc -> hi = mid - 1
                    else -> return cs[mid]
                }
            }
            return null
        }

        open fun getOrCreate(c: Char): TrieNode<T> {
            val lc = lowerFast(c)
            val ks = keys
            if (ks == null) {
                val sc = singleChild
                if (sc == null) {
                    val created = TrieNode<T>()
                    singleChar = lc
                    singleChild = created
                    return created
                }
                if (singleChar == lc) return sc
                val created = TrieNode<T>()
                if (lc < singleChar) {
                    keys = charArrayOf(lc, singleChar)
                    children = arrayOf(created, sc)
                } else {
                    keys = charArrayOf(singleChar, lc)
                    children = arrayOf(sc, created)
                }
                singleChild = null
                singleChar = '\u0000'
                return created
            }
            val cs = children!!
            val n = ks.size
            var lo = 0
            var hi = n - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val k = ks[mid]
                when {
                    k < lc -> lo = mid + 1
                    k > lc -> hi = mid - 1
                    else -> return cs[mid]!!
                }
            }
            val newKeys = CharArray(n + 1)
            ks.copyInto(newKeys, 0, 0, lo)
            newKeys[lo] = lc
            ks.copyInto(newKeys, lo + 1, lo, n)
            val newChildren = arrayOfNulls<TrieNode<T>>(n + 1)
            System.arraycopy(cs, 0, newChildren, 0, lo)
            val created = TrieNode<T>()
            newChildren[lo] = created
            System.arraycopy(cs, lo, newChildren, lo + 1, n - lo)
            keys = newKeys
            children = newChildren
            return created
        }
    }

    /** Root-only O(1) 128-slot ASCII lookup table (plus HashMap fallback for non-ASCII scripts). */
    private class RootTrieNode<T> : TrieNode<T>() {
        private var ascii: Array<TrieNode<T>?>? = null
        private var extra: HashMap<Char, TrieNode<T>>? = null

        override fun child(c: Char): TrieNode<T>? {
            val lc = lowerFast(c)
            val code = lc.code
            return if (code < 128) ascii?.get(code) else extra?.get(lc)
        }

        override fun getOrCreate(c: Char): TrieNode<T> {
            val lc = lowerFast(c)
            val code = lc.code
            if (code < 128) {
                val table = ascii ?: arrayOfNulls<TrieNode<T>>(128).also { ascii = it }
                return table[code] ?: TrieNode<T>().also { table[code] = it }
            }
            val map = extra ?: HashMap<Char, TrieNode<T>>(4).also { extra = it }
            return map.getOrPut(lc) { TrieNode() }
        }
    }

    private class CompiledRule(
        val right: String,
        val rightCap: String,
        val canSentenceCap: Boolean,
    )

    private class CompiledMemoryIndex(
        val snap: MemorySnapshot,
        val correctionRoot: TrieNode<CompiledRule>?,
        val vocabRoot: TrieNode<String>?,
        val whisperVocabPrefix: String,
        val llmContext: String,
        val geminiVocab: List<String>,
    )

    @Volatile private var indexCache: CompiledMemoryIndex? = null

    private fun indexFor(snap: MemorySnapshot): CompiledMemoryIndex {
        val cached = indexCache
        if (cached != null && cached.snap === snap) return cached
        return buildIndex(snap).also { indexCache = it }
    }

    private fun buildIndex(snap: MemorySnapshot): CompiledMemoryIndex {
        var corrRoot: TrieNode<CompiledRule>? = null
        if (snap.corrections.isNotEmpty()) {
            val root = RootTrieNode<CompiledRule>()
            // Insert longest-first (tie-break: keep earlier rule if duplicate key)
            for (rule in snap.corrections) {
                if (rule.wrong.isEmpty()) continue
                var node: TrieNode<CompiledRule> = root
                for (k in 0 until rule.wrong.length) {
                    node = node.getOrCreate(rule.wrong[k])
                }
                if (node.value == null) {
                    val rep = rule.right
                    val canCap = rep.isNotEmpty() && rep[0].isLowerCase() && !hasSpecialCasing(rep)
                    val repCap = if (canCap) rep.replaceFirstChar { it.uppercaseChar() } else rep
                    node.value = CompiledRule(rep, repCap, canCap)
                }
            }
            corrRoot = root
        }

        var vocabRoot: TrieNode<String>? = null
        if (snap.vocab.isNotEmpty()) {
            var root: RootTrieNode<String>? = null
            for (entry in snap.vocab) {
                val w = entry.word
                if (w.isEmpty() || !hasSpecialCasing(w)) continue
                val r = root ?: RootTrieNode<String>().also { root = it }
                var node: TrieNode<String> = r
                for (k in 0 until w.length) {
                    node = node.getOrCreate(w[k])
                }
                if (node.value == null) node.value = w
            }
            vocabRoot = root
        }

        val sortedVocab = if (snap.vocab.size > 1) {
            snap.vocab.sortedWith(compareByDescending<VocabEntry> { it.hits }.thenByDescending { it.addedAt })
        } else {
            snap.vocab
        }
        val sortedCorr = if (snap.corrections.size > 1) {
            snap.corrections.sortedWith(compareByDescending<CorrectionRule> { it.hits }.thenByDescending { it.addedAt })
        } else {
            snap.corrections
        }

        // Precompute Whisper vocabulary prefix (<= 340 chars).
        val whisperPrefix = if (sortedVocab.isEmpty() && sortedCorr.isEmpty()) {
            ""
        } else {
            val seen = HashSet<String>(64)
            val sb = StringBuilder(360)
            sb.append("Vocabulary: ")
            var first = true
            var full = false
            fun tryAdd(term: String) {
                if (full || !seen.add(term)) return
                val extraLen = if (first) term.length else term.length + 2
                if (sb.length + extraLen > 340) {
                    full = true
                    return
                }
                if (!first) sb.append(", ")
                sb.append(term)
                first = false
            }
            for (v in sortedVocab) {
                tryAdd(v.word)
                if (full) break
            }
            if (!full) {
                for (c in sortedCorr) {
                    if (c.right.length <= 40) tryAdd(c.right)
                    if (full) break
                }
            }
            if (first) "" else sb.append('.').toString()
        }

        // Precompute LLM system memory context.
        val llmCtx = if (snap.isEmpty) {
            ""
        } else {
            val sb = StringBuilder(256)
            if (sortedVocab.isNotEmpty()) {
                sb.append("User vocabulary (prefer these exact spellings): ")
                val limit = minOf(40, sortedVocab.size)
                for (k in 0 until limit) {
                    if (k > 0) sb.append(", ")
                    sb.append(sortedVocab[k].word)
                }
            }
            if (sortedCorr.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append("Known speech corrections: ")
                val limit = minOf(25, sortedCorr.size)
                for (k in 0 until limit) {
                    if (k > 0) sb.append("; ")
                    sb.append('"').append(sortedCorr[k].wrong).append("\" -> \"").append(sortedCorr[k].right).append('"')
                }
            }
            sb.toString()
        }

        // Precompute hit-ranked top-120 Gemini customVocabulary (manual entries prioritized, then hits).
        val geminiVocab = if (snap.isEmpty) {
            emptyList()
        } else {
            val terms = LinkedHashSet<String>(MAX_GEMINI_VOCAB)
            for (v in sortedVocab) {
                if (!v.autoLearned && terms.add(v.word) && terms.size >= MAX_GEMINI_VOCAB) break
            }
            if (terms.size < MAX_GEMINI_VOCAB) {
                for (v in sortedVocab) {
                    if (terms.add(v.word) && terms.size >= MAX_GEMINI_VOCAB) break
                }
            }
            if (terms.size < MAX_GEMINI_VOCAB) {
                for (c in sortedCorr) {
                    if (c.right.length <= 48 && terms.add(c.right) && terms.size >= MAX_GEMINI_VOCAB) break
                }
            }
            terms.toList()
        }

        return CompiledMemoryIndex(snap, corrRoot, vocabRoot, whisperPrefix, llmCtx, geminiVocab)
    }

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "memory.json")

    fun load(ctx: Context) {
        if (loaded) return
        synchronized(this) {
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
                indexFor(parsed)
            } else {
                readFailed = true
            }
            loaded = true
        }
    }

    @Synchronized
    fun addVocab(ctx: Context, rawWord: String, autoLearned: Boolean = false): Boolean {
        load(ctx)
        val current = _snapshot.value
        val updated = current.vocab.toMutableList()
        val changed = mutateVocabList(updated, rawWord, autoLearned, System.currentTimeMillis())
        if (!changed && updated.size == current.vocab.size) {
            // Check if hit count incremented even if word spelling didn't change
            if (updated == current.vocab) return false
        }
        val trimmed = updated.sortedByDescending { it.addedAt }.take(MAX_VOCAB)
        _snapshot.value = current.copy(vocab = trimmed)
        save(ctx)
        return changed
    }

    /** Adds comma- or newline-separated words/phrases in one batched sort + save. */
    @Synchronized
    fun addVocabBulk(ctx: Context, input: String): Int {
        load(ctx)
        val current = _snapshot.value
        val updated = current.vocab.toMutableList()
        val baseNow = System.currentTimeMillis()
        var added = 0
        var mutated = false
        var offset = 0L
        for (part in input.split(',', '\n', ';')) {
            val beforeSize = updated.size
            if (mutateVocabList(updated, part, autoLearned = false, now = baseNow + offset++)) {
                added++
                mutated = true
            } else if (updated.size != beforeSize || part.trim().length in 2..60) {
                mutated = true
            }
        }
        if (mutated) {
            val trimmed = updated.sortedByDescending { it.addedAt }.take(MAX_VOCAB)
            _snapshot.value = current.copy(vocab = trimmed)
            save(ctx)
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
        val current = _snapshot.value
        val updatedCorr = current.corrections.toMutableList()
        val updatedVocab = current.vocab.toMutableList()
        val now = System.currentTimeMillis()
        val result = mutateCorrectionLists(updatedCorr, updatedVocab, rawWrong, rawRight, autoLearned, now)
        if (!result.mutated) return false
        _snapshot.value = MemorySnapshot(
            vocab = updatedVocab.sortedByDescending { it.addedAt }.take(MAX_VOCAB),
            corrections = updatedCorr.sortedByDescending { it.addedAt }.take(MAX_CORRECTIONS),
        )
        save(ctx)
        return result.changed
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
        val targetFile = file(ctx)
        _snapshot.value = MemorySnapshot()
        indexCache = null
        loaded = true
        readFailed = false
        saveScheduled.set(false)
        io.execute { runCatching { targetFile.delete() } }
    }

    /**
     * Learns vocabulary and safe correction rules from a user edit (`original` → `edited`).
     * Batches all mutations into a single sort, snapshot emission, and coalesced disk write.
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
        val current = _snapshot.value
        val updatedCorr = current.corrections.toMutableList()
        val updatedVocab = current.vocab.toMutableList()
        val baseNow = System.currentTimeMillis()
        var offset = 0L
        var anyMutated = false
        val learned = ArrayList<LearnedChange>()
        for ((wrong, right) in extracted.corrections) {
            val res = mutateCorrectionLists(updatedCorr, updatedVocab, wrong, right, autoLearned, baseNow + offset++)
            if (res.mutated) anyMutated = true
            if (res.changed) {
                learned += LearnedChange("$wrong → $right", isCorrection = true, key = wrong)
            }
        }
        for (word in extracted.vocab) {
            if (learned.any { it.isCorrection && it.display.endsWith("→ $word") }) continue
            val changed = mutateVocabList(updatedVocab, word, autoLearned, baseNow + offset++)
            if (changed) {
                anyMutated = true
                learned += LearnedChange(word, isCorrection = false, key = word)
            }
        }
        if (anyMutated) {
            _snapshot.value = MemorySnapshot(
                vocab = updatedVocab.sortedByDescending { it.addedAt }.take(MAX_VOCAB),
                corrections = updatedCorr.sortedByDescending { it.addedAt }.take(MAX_CORRECTIONS),
            )
            save(ctx)
        }
        return learned
    }

    /** Undo just this learning operation. Later dictionary edits always win. */
    @Synchronized
    internal fun undoLearning(ctx: Context, before: MemorySnapshot, learned: MemorySnapshot): Boolean {
        if (_snapshot.value !== learned) return false
        _snapshot.value = before
        save(ctx)
        return true
    }

    private data class MutateResult(val mutated: Boolean, val changed: Boolean)

    private fun mutateVocabList(
        updated: MutableList<VocabEntry>,
        rawWord: String,
        autoLearned: Boolean,
        now: Long,
    ): Boolean {
        val word = normalizeSpaces(rawWord)
        if (word.length < 2 || word.length > 60) return false
        val existingIdx = updated.indexOfFirst { it.word.equals(word, ignoreCase = true) }
        return if (existingIdx >= 0) {
            val prev = updated[existingIdx]
            if (autoLearned && !prev.autoLearned && word != prev.word) return false
            updated[existingIdx] = prev.copy(
                word = word,
                autoLearned = prev.autoLearned && autoLearned,
                addedAt = now,
                hits = prev.hits + 1,
            )
            prev.word != word
        } else {
            updated.add(0, VocabEntry(word = word, autoLearned = autoLearned, addedAt = now, hits = 1))
            true
        }
    }

    private fun mutateCorrectionLists(
        updatedCorr: MutableList<CorrectionRule>,
        updatedVocab: MutableList<VocabEntry>,
        rawWrong: String,
        rawRight: String,
        autoLearned: Boolean,
        now: Long,
    ): MutateResult {
        val wrong = normalizeSpaces(rawWrong)
        val right = normalizeSpaces(rawRight)
        if (wrong.isEmpty() || right.isEmpty() || wrong == right || wrong.length > 60 || right.length > 60) {
            return MutateResult(mutated = false, changed = false)
        }
        val existingIdx = updatedCorr.indexOfFirst { it.wrong.equals(wrong, ignoreCase = true) }
        val changed = if (existingIdx >= 0) {
            val prev = updatedCorr[existingIdx]
            if (autoLearned && !prev.autoLearned && prev.right != right) {
                return MutateResult(mutated = false, changed = false)
            }
            updatedCorr[existingIdx] = prev.copy(
                wrong = wrong,
                right = right,
                autoLearned = prev.autoLearned && autoLearned,
                addedAt = now,
                hits = prev.hits + 1,
            )
            prev.right != right
        } else {
            updatedCorr.add(0, CorrectionRule(wrong = wrong, right = right, autoLearned = autoLearned, addedAt = now))
            true
        }
        if (isDistinctiveVocab(right)) {
            mutateVocabList(updatedVocab, right, autoLearned, now)
        }
        return MutateResult(mutated = true, changed = changed)
    }

    private fun normalizeSpaces(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        var needsCollapse = false
        for (i in 0 until trimmed.length) {
            val c = trimmed[i]
            if (c.isWhitespace() && (c != ' ' || (i + 1 < trimmed.length && trimmed[i + 1].isWhitespace()))) {
                needsCollapse = true
                break
            }
        }
        if (!needsCollapse) return trimmed
        return MULTI_SPACE.replace(trimmed, " ")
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

    /** Hit-ranked top vocabulary list for Gemini customVocabulary (keeps Live setup frame compact). */
    fun geminiVocabulary(ctx: Context): List<String> {
        load(ctx)
        val snap = _snapshot.value
        if (snap.isEmpty) return emptyList()
        return indexFor(snap).geminiVocab
    }

    // ---- Pure functions (unit-testable without Android Context) ----

    data class ExtractedLearnings(
        val corrections: List<Pair<String, String>>,
        val vocab: List<String>,
    )

    /**
     * Diffs [original] vs [edited] at word level and extracts safe correction rules & vocabulary.
     * Trims identical prefix and suffix before running a flattened 1D LCS table so single-word
     * edits in long transcripts run in O(N) rather than O(N^2).
     */
    fun extractLearnings(original: String, edited: String): ExtractedLearnings {
        val origTokens = tokenizeWords(original)
        val editTokens = tokenizeWords(edited)
        if (origTokens.isEmpty() || editTokens.isEmpty()) return ExtractedLearnings(emptyList(), emptyList())
        if (origTokens == editTokens) return ExtractedLearnings(emptyList(), emptyList())
        if (origTokens.size > 160 || editTokens.size > 160) return ExtractedLearnings(emptyList(), emptyList())

        val n = origTokens.size
        val m = editTokens.size
        val minLen = minOf(n, m)

        var prefix = 0
        while (prefix < minLen && origTokens[prefix] == editTokens[prefix]) prefix++
        var suffix = 0
        while (suffix < minLen - prefix &&
            origTokens[n - 1 - suffix] == editTokens[m - 1 - suffix]
        ) suffix++

        val nMid = n - prefix - suffix
        val mMid = m - prefix - suffix

        // Flattened 1D LCS table on the differing middle slice only.
        val stride = mMid + 1
        val dp = IntArray((nMid + 1) * stride)
        for (i in nMid - 1 downTo 0) {
            val rowOff = i * stride
            val nextRowOff = rowOff + stride
            val origTok = origTokens[prefix + i]
            for (j in mMid - 1 downTo 0) {
                dp[rowOff + j] = if (origTok == editTokens[prefix + j]) {
                    dp[nextRowOff + j + 1] + 1
                } else {
                    maxOf(dp[nextRowOff + j], dp[rowOff + j + 1])
                }
            }
        }

        val anchors = ArrayList<Pair<Int, Int>>(minOf(nMid, mMid) + 1)
        var i = 0
        var j = 0
        while (i < nMid && j < mMid) {
            val rowOff = i * stride
            when {
                origTokens[prefix + i] == editTokens[prefix + j] -> {
                    anchors += (prefix + i) to (prefix + j)
                    i++
                    j++
                }
                dp[rowOff + stride + j] >= dp[rowOff + j + 1] -> i++
                else -> j++
            }
        }
        anchors += (prefix + nMid) to (prefix + mMid)

        val corrections = LinkedHashMap<String, String>()
        val vocab = LinkedHashSet<String>()
        var prevI = prefix
        var prevJ = prefix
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

            val wrong = if (origSpan.size == 1) origSpan[0] else origSpan.joinToString(" ")
            val right = if (editSpan.size == 1) editSpan[0] else editSpan.joinToString(" ")
            if (wrong == right || right.length > 48) continue

            // Case 1: Casing-only fix ("github" → "GitHub", "adb" → "ADB", "wispr flow" → "Wispr Flow").
            if (wrong.equals(right, ignoreCase = true)) {
                val simpleStartCap = atSentenceStart &&
                    editSpan.size == 1 &&
                    right[0].isUpperCase() &&
                    isRestLower(right) &&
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
                if (wrongAllCommon && rightAllCommon) continue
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

    /** Applies deterministic correction rules and distinctive vocabulary casing in O(N) via cached Tries. */
    fun applyDeterministic(text: String, snap: MemorySnapshot): String {
        if (text.isBlank() || snap.isEmpty) return text
        val index = indexFor(snap)
        var out = text
        index.correctionRoot?.let { out = applyCorrectionsTrie(out, it) }
        index.vocabRoot?.let { out = applyVocabTrie(out, it) }
        return out
    }

    private fun applyCorrectionsTrie(text: String, root: TrieNode<CompiledRule>): String {
        val len = text.length
        var sb: StringBuilder? = null
        var copied = 0
        var i = 0
        var prevWasWord = false

        while (i < len) {
            val c = text[i]
            if (!prevWasWord) {
                val first = root.child(c)
                if (first != null) {
                    var node: TrieNode<CompiledRule> = first
                    var j = i + 1
                    var bestEnd = -1
                    var bestRule: CompiledRule? = null
                    while (true) {
                        val r = node.value
                        if (r != null && (j == len || !isBoundaryWordChar(text[j]))) {
                            bestEnd = j
                            bestRule = r
                        }
                        if (j == len) break
                        node = node.child(text[j]) ?: break
                        j++
                    }
                    if (bestRule != null) {
                        val out = sb ?: StringBuilder(len + 16).also { sb = it }
                        out.append(text, copied, i)
                        val useCap = bestRule.canSentenceCap &&
                            text[i].isUpperCase() &&
                            isSentenceBoundaryBefore(out, out.length)
                        out.append(if (useCap) bestRule.rightCap else bestRule.right)
                        copied = bestEnd
                        i = bestEnd
                        prevWasWord = isBoundaryWordChar(text[bestEnd - 1])
                        continue
                    }
                }
            }
            prevWasWord = isBoundaryWordChar(c)
            i++
        }
        val out = sb ?: return text
        return out.append(text, copied, len).toString()
    }

    private fun applyVocabTrie(text: String, root: TrieNode<String>): String {
        val len = text.length
        var sb: StringBuilder? = null
        var copied = 0
        var i = 0
        var prevWasWord = false

        while (i < len) {
            val c = text[i]
            if (!prevWasWord) {
                val first = root.child(c)
                if (first != null) {
                    var node: TrieNode<String> = first
                    var j = i + 1
                    var bestEnd = -1
                    var bestWord: String? = null
                    while (true) {
                        val w = node.value
                        if (w != null && (j == len || !isBoundaryWordChar(text[j]))) {
                            bestEnd = j
                            bestWord = w
                        }
                        if (j == len) break
                        node = node.child(text[j]) ?: break
                        j++
                    }
                    if (bestWord != null) {
                        // Zero-allocation fast-skip when text already matches exact casing!
                        if (!text.regionMatches(i, bestWord, 0, bestWord.length, ignoreCase = false)) {
                            val out = sb ?: StringBuilder(len).also { sb = it }
                            out.append(text, copied, i).append(bestWord)
                            copied = bestEnd
                        }
                        i = bestEnd
                        prevWasWord = isBoundaryWordChar(text[bestEnd - 1])
                        continue
                    }
                }
            }
            prevWasWord = isBoundaryWordChar(c)
            i++
        }
        val out = sb ?: return text
        return out.append(text, copied, len).toString()
    }

    /** Builds a concise Whisper biasing prompt (<= 550 chars) from personal vocabulary + tail context. */
    fun buildWhisperPrompt(snap: MemorySnapshot, tailContext: String? = null): String {
        val prefix = if (snap.isEmpty) "" else indexFor(snap).whisperVocabPrefix
        val tail = tailContext?.trim().orEmpty()
        if (tail.isEmpty()) return prefix
        if (prefix.isEmpty()) {
            return if (tail.length <= 550) tail else tail.takeLast(550).substringAfter(' ', tail.takeLast(550))
        }
        val budget = (550 - prefix.length - 1).coerceAtLeast(0)
        if (budget <= 20) return prefix
        val sb = StringBuilder(prefix.length + 1 + minOf(tail.length, budget))
        sb.append(prefix).append(' ')
        if (tail.length <= budget) {
            sb.append(tail)
        } else {
            val start = tail.length - budget
            val sp = tail.indexOf(' ', start)
            if (sp >= 0 && sp + 1 < tail.length) sb.append(tail, sp + 1, tail.length)
            else sb.append(tail, start, tail.length)
        }
        return sb.toString().trim()
    }

    /** Formats vocabulary & correction rules cleanly for the LLM Smart Cleanup system prompt. */
    fun buildLlmMemoryContext(snap: MemorySnapshot): String {
        if (snap.isEmpty) return ""
        return indexFor(snap).llmContext
    }

    private fun tokenizeWords(text: String): List<String> {
        val len = text.length
        val out = ArrayList<String>(16)
        var i = 0
        while (i < len) {
            while (i < len && !Character.isLetterOrDigit(text.codePointAt(i))) {
                i += Character.charCount(text.codePointAt(i))
            }
            if (i >= len) break
            val start = i
            while (i < len && UnicodeWord.isWordOrJoinerAt(text, i)) {
                i += Character.charCount(text.codePointAt(i))
            }
            var s = start
            var e = i
            while (s < e && (text[s] == '\'' || text[s] == '’' || text[s] == '-')) s++
            while (e > s && (text[e - 1] == '\'' || text[e - 1] == '’' || text[e - 1] == '-')) e--
            if (e > s) out += text.substring(s, e)
        }
        return out
    }

    private fun isRestLower(s: String): Boolean {
        for (i in 1 until s.length) if (!s[i].isLowerCase()) return false
        return true
    }

    private fun hasSpecialCasing(word: String): Boolean {
        val len = word.length
        if (len == 0) return false
        var hasUpper = false
        var hasLower = false
        var hasInternalUpper = false
        var hasLetter = false
        var allLettersUpper = true
        var spaceCount = 0
        var allWordsCap = word[0].isUpperCase()

        for (i in 0 until len) {
            val c = word[i]
            if (c == ' ') {
                spaceCount++
                if (i + 1 >= len || !word[i + 1].isUpperCase()) allWordsCap = false
            } else if (c.isLetter()) {
                hasLetter = true
                if (c.isUpperCase()) {
                    hasUpper = true
                    if (i > 0) hasInternalUpper = true
                } else {
                    allLettersUpper = false
                    if (c.isLowerCase()) hasLower = true
                }
            }
        }
        if (hasUpper && hasLower && hasInternalUpper) return true
        if (len >= 2 && hasLetter && allLettersUpper) return true
        if (word[0].isUpperCase()) {
            if (spaceCount >= 1 && allWordsCap) return true
            if (word.lowercase() !in COMMON_WORDS) return true
        }
        return false
    }

    private fun isDistinctiveVocab(phrase: String): Boolean {
        if (phrase.length < 2 || phrase.length > 48) return false
        if (hasSpecialCasing(phrase)) return true
        var i = 0
        val len = phrase.length
        while (i < len) {
            var e = phrase.indexOf(' ', i)
            if (e < 0) e = len
            if (e - i >= 3 && phrase.substring(i, e).lowercase() !in COMMON_WORDS) return true
            i = e + 1
        }
        return false
    }

    private fun isSentenceBoundaryBefore(text: CharSequence, index: Int): Boolean {
        var k = index - 1
        while (k >= 0 && text[k].isWhitespace()) k--
        return k < 0 || text[k] in ".!?\n"
    }

    private fun isBoundaryWordChar(c: Char): Boolean =
        c.isSurrogate() || UnicodeWord.isWordOrJoinerCodePoint(c.code)

    internal fun isCommonEnglishWord(word: String) = word in COMMON_WORDS

    private fun lowerFast(c: Char): Char =
        if (c in 'A'..'Z') (c.code or 0x20).toChar() else c.lowercaseChar()

    private fun save(ctx: Context) {
        if (readFailed) return
        val targetFile = file(ctx)
        if (!saveScheduled.compareAndSet(false, true)) return
        io.execute {
            saveScheduled.set(false)
            if (readFailed) return@execute
            val snap = _snapshot.value
            val payload = toJson(snap)
            runCatching {
                val tmp = File(targetFile.parentFile, targetFile.name + ".tmp")
                FileOutputStream(tmp).use {
                    it.write(payload.toByteArray(Charsets.UTF_8))
                    it.fd.sync()
                }
                if (!tmp.renameTo(targetFile)) tmp.delete()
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
