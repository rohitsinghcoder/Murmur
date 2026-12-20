package com.murmur.snap

internal data class PressEvent(
    val downMs: Long,
    val eventMs: Long,
    val isDown: Boolean,
)

/**
 * Accept physical Snap Key presses from the system input policy on the tested OnePlus.
 * Triggers immediately on ACTION_DOWN (suppressing duplicates, repeats, and the matching ACTION_UP),
 * with an ACTION_UP fallback if a press only logs release.
 *
 * Uses zero-allocation ASCII scanning rather than regular expressions to avoid GC and CPU wakeups
 * in the persistent background log reader.
 */
internal class SnapPress(private val startedMs: Long) {
    companion object {
        private const val PREFIX_PWM = "KEYLOG_PhoneWindowManagerExtImpl("
        private const val PREFIX_NOTIFY = "KEYLOG_Notify("

        private fun isLevel(c: Char): Boolean =
            c == 'V' || c == 'D' || c == 'I' || c == 'W' || c == 'E' || c == 'F'

        private fun isWordChar(c: Char): Boolean =
            (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'

        /**
         * Returns true only if [line] carries a system-UID log header (not this app's own UID).
         * Inspects only the brief+uid prefix; never retains or forwards message text.
         */
        fun isSystemLogLine(line: String, myUid: Int): Boolean {
            val n = line.length
            if (n < 7 || !isLevel(line[0]) || line[1] != '/') return false
            var i = 2
            while (i < n) {
                val c = line[i]
                if (c == '(') break
                if (c == '\r' || c == '\n') return false
                i++
            }
            if (i <= 2 || i >= n) return false
            i++ // skip '('
            while (i < n && line[i] == ' ') i++
            if (i >= n) return false

            val tokenEnd: Int
            var isSystem = false
            var uid = -1
            when {
                line.startsWith("system", i) -> {
                    tokenEnd = i + 6
                    isSystem = true
                }
                line.startsWith("root", i) -> {
                    tokenEnd = i + 4
                    isSystem = true
                }
                line[i] in '0'..'9' -> {
                    var acc = 0
                    var k = i
                    while (k < n && line[k] in '0'..'9') {
                        val d = line[k] - '0'
                        if (acc > (Int.MAX_VALUE - d) / 10) return false
                        acc = acc * 10 + d
                        k++
                    }
                    tokenEnd = k
                    uid = acc
                }
                else -> return false
            }
            var j = tokenEnd
            while (j < n && line[j] == ' ') j++
            if (j >= n || line[j] != ':') return false
            return isSystem || (uid != myUid && uid < 10_000)
        }

        private fun matchKeylogHeaderEnd(line: String): Int {
            val n = line.length
            if (n < 40 || !isLevel(line[0]) || line[1] != '/') return -1
            var i = when {
                line.startsWith(PREFIX_PWM, 2) -> 2 + PREFIX_PWM.length
                line.startsWith(PREFIX_NOTIFY, 2) -> 2 + PREFIX_NOTIFY.length
                else -> return -1
            }
            while (i < n && line[i] == ' ') i++
            i = when {
                line.startsWith("1000", i) -> i + 4
                line.startsWith("system", i) -> i + 6
                else -> return -1
            }
            while (i < n && line[i] == ' ') i++
            return if (i < n && line[i] == ':') i + 1 else -1
        }

        private fun hasBoundedToken(line: String, start: Int, token: String): Boolean {
            var idx = line.indexOf(token, start)
            while (idx >= 0) {
                val end = idx + token.length
                val leftOk = idx == start || !isWordChar(line[idx - 1])
                val rightOk = end == line.length || !isWordChar(line[end])
                if (leftOk && rightOk) return true
                idx = line.indexOf(token, idx + 1)
            }
            return false
        }

        private fun parseLongField(line: String, start: Int, keyEq: String): Long {
            val n = line.length
            var idx = line.indexOf(keyEq, start)
            while (idx >= 0) {
                if (idx == start || !isWordChar(line[idx - 1])) {
                    var i = idx + keyEq.length
                    val digitsStart = i
                    var acc = 0L
                    while (i < n) {
                        val d = line[i] - '0'
                        if (d !in 0..9) break
                        if (acc > (Long.MAX_VALUE - d) / 10L) return -1L
                        acc = acc * 10L + d
                        i++
                    }
                    if (i > digitsStart && (i == n || !isWordChar(line[i]))) return acc
                }
                idx = line.indexOf(keyEq, idx + 1)
            }
            return -1L
        }
    }

    private var lastDownMs = -1L
    private var lastAcceptedMs = -1L

    fun parse(line: String, nowMs: Long): PressEvent? {
        val bodyStart = matchKeylogHeaderEnd(line)
        if (bodyStart < 0) return null
        if (line.indexOf("KEYCODE_ACTION_BUTTON_CLICK", bodyStart) < 0) return null
        if (!hasBoundedToken(line, bodyStart, "scanCode=735")) return null
        val isDown = line.indexOf("ACTION_DOWN", bodyStart) >= 0
        val isUp = line.indexOf("ACTION_UP", bodyStart) >= 0
        if (isDown == isUp) return null
        // ColorOS logs the hardware timestamps in nanoseconds on the uptime clock.
        val rawEvent = parseLongField(line, bodyStart, "eventTime=")
        if (rawEvent < 0L) return null
        val rawDown = parseLongField(line, bodyStart, "downTime=")
        if (rawDown < 0L) return null
        val eventMs = rawEvent / 1_000_000L
        val downMs = rawDown / 1_000_000L
        if (downMs < startedMs || eventMs < downMs || nowMs - eventMs !in -200L..3000L) return null
        if (isDown) {
            val repeatCount = parseLongField(line, bodyStart, "repeatCount=").let { if (it < 0L) 0L else it }
            if (repeatCount > 0L || eventMs - downMs > 250L) return null
            if (downMs == lastDownMs) return null
            if (lastAcceptedMs >= 0L && eventMs - lastAcceptedMs < 400L) return null
            lastDownMs = downMs
            lastAcceptedMs = eventMs
            return PressEvent(downMs, eventMs, isDown = true)
        }
        // ACTION_UP: skip if already handled on ACTION_DOWN; otherwise accept as fallback.
        if (downMs == lastDownMs) return null
        if (lastAcceptedMs >= 0L && eventMs - lastAcceptedMs < 400L) return null
        lastDownMs = downMs
        lastAcceptedMs = eventMs
        return PressEvent(downMs, eventMs, isDown = false)
    }

    fun accept(line: String, nowMs: Long): Boolean = parse(line, nowMs) != null
}
