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
 */
internal class SnapPress(private val startedMs: Long) {
    companion object {
        private val systemHeader = Regex("""^[VDIWEF]/[^(\r\n]+\(\s*(\d+|system|root)\s*:""")

        /**
         * Returns true only if [line] carries a system-UID log header (not this app's own UID).
         * Inspects only the brief+uid prefix; never retains or forwards message text.
         */
        fun isSystemLogLine(line: String, myUid: Int): Boolean {
            val m = systemHeader.find(line) ?: return false
            val token = m.groupValues[1]
            if (token == "system" || token == "root") return true
            val uid = token.toIntOrNull() ?: return false
            return uid != myUid && uid < 10_000
        }
    }

    private val writer = Regex("""^[VDIWEF]/KEYLOG_(?:PhoneWindowManagerExtImpl|Notify)\(\s*(?:1000|system)\s*:""")
    private val scan = Regex("""\bscanCode=735\b""")
    private val time = Regex("""\beventTime=(\d+)\b""")
    private val down = Regex("""\bdownTime=(\d+)\b""")
    private val repeat = Regex("""\brepeatCount=(\d+)\b""")
    private var lastDownMs = -1L
    private var lastAcceptedMs = -1L

    fun parse(line: String, nowMs: Long): PressEvent? {
        if (!writer.containsMatchIn(line) || "KEYCODE_ACTION_BUTTON_CLICK" !in line ||
            !scan.containsMatchIn(line)) return null
        val isDown = "ACTION_DOWN" in line
        val isUp = "ACTION_UP" in line
        if (isDown == isUp) return null
        // ColorOS logs the hardware timestamps in nanoseconds on the uptime clock.
        val eventMs = time.find(line)?.groupValues?.get(1)?.toLongOrNull()?.div(1_000_000) ?: return null
        val downMs = down.find(line)?.groupValues?.get(1)?.toLongOrNull()?.div(1_000_000) ?: return null
        if (downMs < startedMs || eventMs < downMs || nowMs - eventMs !in -200L..3000L) return null
        if (isDown) {
            val repeatCount = repeat.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (repeatCount > 0 || eventMs - downMs > 250L) return null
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
