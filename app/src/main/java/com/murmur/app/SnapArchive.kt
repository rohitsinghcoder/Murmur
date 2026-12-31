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
    val first = mutableListOf<Int>()
    val dismiss = mutableListOf<Int>()
    val check = mutableListOf<Int>()
    val copy = mutableListOf<Int>()
    val longCopy = mutableListOf<Int>()
    val noWords = mutableListOf<Int>()
    var samples = 0
    var empty = 0
    var failed = 0
    var cancelled = 0
    forEach(days, day) { _, row ->
        fun field(key: String) = row.substringAfter(" $key=", "").substringBefore(' ').toIntOrNull() ?: -1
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
            if (field("audioMs") >= 30_000) longCopy.add(it)
        }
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
    }
}
