package com.murmur.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@Immutable
data class Dictation(
    val id: Long,
    val text: String,
    val at: Long,
    val audioMs: Long,
    /** Name of the app the text went into, or null for Murmur's own test box. */
    val app: String?,
    /** Short engine tag (e.g. "Cloud", "Offline"), or null for legacy entries. */
    val source: String? = null,
) {
    /** Worked out on first use without Regex or List<String> allocations. */
    val words: Int by lazy(LazyThreadSafetyMode.NONE) { countWords(text) }
}

private fun countWords(text: String): Int {
    var count = 0
    var inWord = false
    for (i in 0 until text.length) {
        if (text[i].isWhitespace()) {
            inWord = false
        } else if (!inWord) {
            inWord = true
            count++
        }
    }
    return count
}

/**
 * Every finished dictation, newest first. Stored as one JSON object per line in app-private
 * storage, so adding an entry is a cheap append.
 */
object History {
    private val _items = MutableStateFlow<List<Dictation>>(emptyList())
    val items: StateFlow<List<Dictation>> = _items

    private val _loaded = MutableStateFlow(false)

    /** True once the file has been read, so an empty list really means no history. */
    val loaded: StateFlow<Boolean> = _loaded

    /** Oldest entries beyond this are dropped, so the file and the list stay small. */
    private const val MAX_ITEMS = 5000

    /** Disk writes run here, in order, so saving never blocks the UI or the voice keyboard. */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "murmur-history-io").apply { isDaemon = true }
    }

    private val appLabelCache = ConcurrentHashMap<String, String>()

    private fun file(ctx: Context) = File((ctx.applicationContext ?: ctx).filesDir, "history.jsonl")

    /**
     * The file exists but couldn't be read. Writing it back from the (empty) list would then
     * wipe the history, so only appends happen until a later start reads it.
     */
    @Volatile
    private var readFailed = false

    /** Queues a disk write; a failed one (disk full) is skipped rather than crashing the app. */
    private fun write(block: () -> Unit) = io.execute { runCatching(block) }

    // Clearing history also invalidates completed results waiting for an app label.
    private val clearGeneration = java.util.concurrent.atomic.AtomicLong()

    fun addAsync(ctx: Context, text: String, audioMs: Long, appPackage: String?, source: String?) {
        val generation = clearGeneration.get()
        val app = ctx.applicationContext
        io.execute {
            val label = runCatching { resolveAppLabel(app, appPackage) }.getOrNull()
            synchronized(this) {
                if (generation == clearGeneration.get()) addResolved(app, text, audioMs, label, source)
            }
        }
    }

    fun loadAsync(ctx: Context) {
        if (_loaded.value) return
        val appCtx = ctx.applicationContext ?: ctx
        io.execute { load(appCtx) }
    }

    fun load(ctx: Context) {
        if (_loaded.value) return
        synchronized(this) {
            if (_loaded.value) return
            val appCtx = ctx.applicationContext ?: ctx
            val f = file(appCtx)
            var nonBlankLines = 0
            var parsedCount = 0
            val ring = ArrayDeque<Dictation>(256)
            if (f.exists()) {
                val ok = runCatching {
                    BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8), 16 * 1024).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isBlank()) continue
                            nonBlankLines++
                            val d = runCatching {
                                val o = JSONObject(line)
                                Dictation(
                                    id = o.getLong("id"),
                                    text = o.getString("text"),
                                    at = o.getLong("at"),
                                    audioMs = o.optLong("audioMs"),
                                    app = o.optString("app").ifBlank { null },
                                    source = o.optString("source").ifBlank { null },
                                )
                            }.getOrNull()
                            if (d != null) {
                                parsedCount++
                                if (ring.size == MAX_ITEMS) ring.removeFirst()
                                ring.addLast(d)
                            }
                        }
                    }
                }.isSuccess
                if (!ok) {
                    readFailed = true
                    ring.clear()
                }
            }
            val result = ArrayList<Dictation>(ring.size)
            for (i in ring.size - 1 downTo 0) result.add(ring[i])
            _items.value = result
            _loaded.value = true
            // A line cut short (the app died mid-write) would also swallow the next entry
            // appended to it, so write the file back cleanly; likewise once it grows too long.
            if (!readFailed && (parsedCount != nonBlankLines || parsedCount > MAX_ITEMS)) rewrite(appCtx)
        }
    }

    fun add(ctx: Context, text: String, audioMs: Long, appPackage: String?, source: String? = null) {
        val appCtx = ctx.applicationContext ?: ctx
        addResolved(appCtx, text, audioMs, appPackage?.let { appLabel(appCtx, it) }, source)
    }

    /** Called only on a retry worker. Leave the source clip intact on disk failure. */
    fun saveRetry(ctx: Context, text: String, audioMs: Long, appPackage: String?, source: String) {
        val label = resolveAppLabel(ctx, appPackage)
        load(ctx)
        val (entry, persisted) = synchronized(this) {
            val now = System.currentTimeMillis()
            val entry = Dictation(maxOf(now, (_items.value.firstOrNull()?.id ?: 0) + 1),
                text, now, audioMs, label, source)
            _items.update { listOf(entry) + it }
            entry to io.submit {
                FileOutputStream(file(ctx), true).use {
                    it.write((toJson(entry) + "\n").toByteArray())
                    it.fd.sync()
                }
            }
        }
        try {
            persisted.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            // A failed append must not leave a ghost result alongside the retry.
            _items.update { entries -> entries.filterNot { it === entry } }
            throw e
        }
    }

    @Synchronized
    internal fun addResolved(appCtx: Context, text: String, audioMs: Long, appLabel: String?, source: String?) {
        load(appCtx)
        val now = System.currentTimeMillis()
        // Ids must be unique ([delete] goes by id), even for two entries in the same millisecond.
        val id = maxOf(now, (_items.value.firstOrNull()?.id ?: 0) + 1)
        val entry = Dictation(id, text, now, audioMs, appLabel, source)
        _items.update { listOf(entry) + it }
        if (_items.value.size > MAX_ITEMS * 11 / 10) {
            _items.update { it.take(MAX_ITEMS) }
            rewrite(appCtx)
        } else {
            write { file(appCtx).appendText(toJson(entry) + "\n") }
        }
    }

    /** Updates an entry's text after the user fixes a misheard word in History. */
    @Synchronized
    fun updateText(ctx: Context, id: Long, newText: String) {
        val appCtx = ctx.applicationContext ?: ctx
        load(appCtx)
        val cleaned = newText.trim()
        if (cleaned.isEmpty()) return
        _items.update { list -> list.map { if (it.id == id) it.copy(text = cleaned) else it } }
        rewrite(appCtx)
    }

    @Synchronized
    fun delete(ctx: Context, id: Long) {
        val appCtx = ctx.applicationContext ?: ctx
        load(appCtx)
        _items.update { list -> list.filter { it.id != id } }
        rewrite(appCtx)
    }

    /** Puts back an entry deleted by mistake, in its place by date. */
    @Synchronized
    fun restore(ctx: Context, d: Dictation) {
        val appCtx = ctx.applicationContext ?: ctx
        load(appCtx)
        if (_items.value.any { it.id == d.id }) return
        _items.update { list -> (list + d).sortedByDescending { it.id } }
        rewrite(appCtx)
    }

    @Synchronized
    fun clear(ctx: Context) {
        clearGeneration.incrementAndGet()
        val appCtx = ctx.applicationContext ?: ctx
        _items.value = emptyList()
        // A later load() must not read back the file before it is deleted.
        _loaded.value = true
        readFailed = false
        write {
            val f = file(appCtx)
            f.delete()
            File(f.parentFile, f.name + ".tmp").delete()
        }
    }

    // Enqueue under the same monitor as add/clear. Only capture the immutable list here.
    private fun rewrite(ctx: Context) {
        if (readFailed) return
        val appCtx = ctx.applicationContext ?: ctx
        val snapshot = _items.value
        write { writeSnapshot(file(appCtx), snapshot) }
    }

    internal fun writeSnapshot(f: File, snapshot: List<Dictation>) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8), 16 * 1024).use { writer ->
                    for (i in snapshot.indices.reversed()) {
                        writer.write(toJson(snapshot[i]))
                        writer.newLine()
                    }
                    writer.flush()
                    fos.fd.sync()
                }
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun toJson(d: Dictation) = JSONObject()
        .put("id", d.id)
        .put("text", d.text)
        .put("at", d.at)
        .put("audioMs", d.audioMs)
        .put("app", d.app ?: "")
        .apply { if (!d.source.isNullOrBlank()) put("source", d.source) }
        .toString()

    fun resolveAppLabel(ctx: Context, pkg: String?): String? = pkg?.let { appLabel(ctx, it) }

    private fun appLabel(ctx: Context, pkg: String): String? {
        if (pkg == ctx.packageName) return null
        appLabelCache[pkg]?.let { return it.ifEmpty { null } }
        val resolved = try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            ""
        }
        appLabelCache[pkg] = resolved
        return resolved.ifEmpty { null }
    }
}
