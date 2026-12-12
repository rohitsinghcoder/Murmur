package com.murmur.snap

/** Accept only physical button releases from the system input policy on the tested OnePlus. */
internal class SnapPress(private val startedMs: Long) {
    private val writer = Regex("""^[VDIWEF]/KEYLOG_(?:PhoneWindowManagerExtImpl|Notify)\(\s*(?:1000|system)\s*:""")
    private val scan = Regex("""\bscanCode=735\b""")
    private val time = Regex("""\beventTime=(\d+)\b""")
    private val down = Regex("""\bdownTime=(\d+)\b""")
    private var previous = -1L

    fun accept(line: String, nowMs: Long): Boolean {
        if (!writer.containsMatchIn(line) || "KEYCODE_ACTION_BUTTON_CLICK" !in line ||
            "ACTION_UP" !in line || !scan.containsMatchIn(line)) return false
        // ColorOS logs the hardware timestamps in nanoseconds on the uptime clock.
        val released = time.find(line)?.groupValues?.get(1)?.toLongOrNull()?.div(1_000_000) ?: return false
        val pressed = down.find(line)?.groupValues?.get(1)?.toLongOrNull()?.div(1_000_000) ?: return false
        if (pressed < startedMs || released < pressed || nowMs - released !in 0..1800L) return false
        if (previous >= 0L && released - previous < 400L) return false
        previous = released
        return true
    }
}
