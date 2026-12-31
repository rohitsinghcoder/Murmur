package com.murmur.app

import android.content.Context
import androidx.core.content.edit
import java.io.File
import java.util.concurrent.TimeUnit

/** App-private daily buckets. The day controls expiry and never goes into a timing row. */
internal class SnapArchive(private val dir: File) {
    companion object {
        const val DAYS = 90
        private val numeric = Regex("[a-zA-Z]+=-?[0-9]+")
        private val lock = Any()
        fun open(ctx: Context) = SnapArchive(File(ctx.noBackupFilesDir, "snap-days"))
        fun today() = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis())
    }

    private fun valid(row: String) = row.length in 1..2048 && row.split(' ').all(numeric::matches)

    private fun buckets(day: Long): List<File> = dir.listFiles().orEmpty().filter { file ->
        val age = day - (file.name.toLongOrNull() ?: return@filter false)
        if (age >= DAYS) file.delete()
        age in 0L until DAYS
    }.sortedBy { it.name.toLong() }

    fun append(row: String, day: Long = today()) = synchronized(lock) {
        require(valid(row))
        dir.mkdirs()
        buckets(day)
        File(dir, day.toString()).appendText(row + "\n")
    }

    // The old preference is undated and biased toward peaks. Keep it separately for
    // compatibility, with a single expiration date, outside time-based reports.
    fun maintain(ctx: Context, day: Long = today()) = synchronized(lock) {
        buckets(day)
        val old = ctx.getSharedPreferences("snap_timings", Context.MODE_PRIVATE)
        if (old.contains("beta18")) {
            val since = old.getLong("upgradeDay", -1L)
            if (since < 0) old.edit { putLong("upgradeDay", day) }
            else if (day - since >= DAYS) old.edit { clear() }
        }
    }

    fun recent(ctx: Context): List<String> {
        maintain(ctx)
        val rows = ArrayDeque<String>()
        val files = synchronized(lock) { buckets(today()) }
        for (file in files.asReversed()) {
            val tail = ArrayDeque<String>()
            val reader = try { file.bufferedReader() } catch (_: java.io.FileNotFoundException) { continue }
            reader.useLines { lines ->
                lines.filter(::valid).forEach {
                    tail.addLast(it)
                    if (tail.size > 48 - rows.size) tail.removeFirst()
                }
            }
            tail.asReversed().forEach(rows::addFirst)
            if (rows.size == 48) return rows.toList()
        }
        val old = ctx.getSharedPreferences("snap_timings", Context.MODE_PRIVATE)
            .getString("beta18", null)?.lines().orEmpty().filter(::valid)
        return old.takeLast(48 - rows.size) + rows
    }

    // Stream one day at a time. Never hold the writer lock while sending a dump over ADB.
    fun forEach(days: Int, day: Long = today(), emit: (age: Long, row: String) -> Unit) {
        require(days in 1..DAYS)
        val files = synchronized(lock) { buckets(day) }
        for (file in files) {
            val age = day - file.name.toLong()
            if (age >= days) continue
            // A midnight rotation may remove the oldest file while the report is open.
            val reader = try { file.bufferedReader() } catch (_: java.io.FileNotFoundException) { continue }
            reader.useLines { lines -> lines.filter(::valid).forEach { emit(age, it) } }
        }
    }
}

/** A small, copyable summary on the phone. Only hold the series used for medians. */
internal fun SnapArchive.report(days: Int, day: Long = SnapArchive.today()): String {
    val groups = sortedMapOf<String, MutableList<Int>>()
    val first = mutableListOf<Int>()
    val dismiss = mutableListOf<Int>()
    val check = mutableListOf<Int>()
    val copy = mutableListOf<Int>()
    val longCopy = mutableListOf<Int>()
    val noWords = mutableListOf<Int>()
    val liveWait = mutableListOf<Int>()
    val batchWait = mutableListOf<Int>()
    val longDirect = mutableListOf<Int>()
    val longRetry = mutableListOf<Int>()
    var opens = 0
    var slowOpens = 0
    var live = 0
    var direct = 0
    var batch = 0
    var groq = 0
    var faults = 0
    var timeouts = 0
    var samples = 0
    var empty = 0
    var failed = 0
    var cancelled = 0
    forEach(days, day) { _, row ->
        val fields = " $row"
        fun field(key: String): Int {
            val index = fields.indexOf(" $key=")
            if (index < 0) return -1
            val start = index + key.length + 2
            val end = fields.indexOf(' ', start).takeIf { it >= 0 } ?: fields.length
            return fields.substring(start, end).toIntOrNull() ?: -1
        }
        fun interval(start: String, end: String): Int? {
            val from = field(start)
            val to = field(end)
            return if (from >= 0 && to >= from) to - from else null
        }
        interval("allocStart", "allocated")?.let {
            opens++
            if (it >= 200) slowOpens++
        }
        samples++
        field("firstAudio").takeIf { it >= 0 }?.let(first::add)
        field("checkPosted").takeIf { it >= 0 }?.let(check::add)
        field("pillOff").takeIf { it >= 0 }?.let(dismiss::add)
        when (field("outcome")) {
            SnapTrace.NO_SPEECH -> {
                empty++
                field("closed").takeIf { it >= 0 }?.let(noWords::add)
            }
            SnapTrace.CANCELLED -> cancelled++
            SnapTrace.FAILED -> failed++
        }
        field("copied").takeIf { it >= 0 }?.let {
            copy.add(it)
            val build = field("build")
            val engine = when (field("provider")) {
                SnapTrace.GEMINI -> "Gemini"
                SnapTrace.LIVE -> "Live"
                SnapTrace.GROQ -> "Groq"
                SnapTrace.OFFLINE -> "Offline"
                else -> null
            }
            if (build > 0 && engine != null && field("audioMs") > 0) {
                val length = when (field("audioMs")) {
                    in 1..3999 -> "<4s"
                    in 4000..29999 -> "4–30s"
                    else -> "30s+"
                }
                val retry = maxOf(field("batchStart").takeIf { engine == "Live" } ?: -1,
                    field("groqStart"), field("fallback")) >= 0
                val route = if (retry) "retry" else "direct"
                groups.getOrPut("β$build $engine $length $route") { mutableListOf() }.add(it)
            }
            if (field("audioMs") >= 30_000) longCopy.add(it)
        }
        if (field("provider") != SnapTrace.LIVE || field("localSilence") == 1 ||
            field("outcome") == SnapTrace.CANCELLED) return@forEach
        live++
        when (field("liveErr")) {
            1011 -> faults++
            Gemini.ERR_LIVE_SETUP_TIMEOUT, Gemini.ERR_LIVE_FINISH_TIMEOUT,
            Gemini.ERR_LIVE_SHORT_TIMEOUT, Gemini.ERR_LIVE_AMBIENT_TIMEOUT -> timeouts++
        }
        interval("batchStart", "batchDone")?.let(batchWait::add)
        val copied = field("copied")
        if (copied < 0) return@forEach
        // Earlier builds could try Groq before Gemini. Use the last attempted tier.
        val googleStart = field("batchStart")
        val groqStart = field("groqStart")
        val retried = maxOf(googleStart, groqStart, field("fallback")) >= 0
        when {
            field("fallback") >= 0 -> Unit
            googleStart > groqStart -> batch++
            groqStart > googleStart -> groq++
            !retried && field("liveErr") == 0 -> {
                direct++
                interval("liveEnd", "liveDone")?.let(liveWait::add)
                if (field("audioMs") >= 30_000) longDirect.add(copied)
            }
        }
        if (retried && field("audioMs") >= 30_000) longRetry.add(copied)
    }
    if (samples == 0) return "No Snap Key sessions in the last $days days."
    return buildString {
        append("$days days · $samples sessions · ${copy.size} copies")
        append("\n$empty without words · $cancelled cancelled · $failed failed")
        fun median(label: String, values: MutableList<Int>) {
            if (values.isEmpty()) return
            values.sort()
            val ms = (values[(values.size - 1) / 2] + values[values.size / 2]) / 2
            append("\n$label   $ms ms (${values.size})")
        }
        append("\n\nMedian time (samples)")
        median("Press to first audio", first)
        median("Stop to checkmark", check)
        median("Stop to dismiss request", dismiss)
        median("Stop to copy", copy)
        median("Stop to copy, 30s+", longCopy)
        median("Stop to close, no words", noWords)
        fun p95(values: List<Int>) = values[values.lastIndex - values.size / 20]
        if (first.isNotEmpty()) append("\nFirst audio p95   ${p95(first)} ms")
        if (copy.isNotEmpty()) append("\nStop to copy p95   ${p95(copy)} ms")
        if (opens > 0) append("\nMic opens ≥200 ms   $slowOpens/$opens")
        if (live > 0) {
            append("\n\nGemini Live · $live sessions")
            append("\nError 1011 · $faults   Timeouts · $timeouts")
            append("\nCopies · $direct Live · $batch Gemini retry · $groq Groq")
            median("Live wait", liveWait)
            if (liveWait.isNotEmpty()) {
                val p95 = liveWait[liveWait.size - 1 - liveWait.size / 20]
                append("\nLive wait p95   $p95 ms")
            }
            median("Gemini retry request", batchWait)
            median("30s+ copy, Live", longDirect)
            median("30s+ copy, recovered", longRetry)
        }
        if (groups.isNotEmpty()) {
            append("\n\nStop to copy by build · median / p95 (samples)")
            for ((name, series) in groups.entries.reversed()) {
                series.sort()
                val mid = (series[series.lastIndex / 2] + series[series.size / 2]) / 2
                append("\n$name\n$mid / ${p95(series)} ms (${series.size})")
            }
        }
    }
}
