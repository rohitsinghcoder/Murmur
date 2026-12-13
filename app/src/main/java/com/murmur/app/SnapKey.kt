package com.murmur.app

import android.content.Context
import android.view.KeyEvent
import androidx.core.content.edit

/** A device-local identity. Ignore keyboard text, normal phone controls and auto-repeat. */
internal data class SideKey(val code: Int, val scan: Int) {
    fun eligible(maxKeyCode: Int, name: String): Boolean =
        (code == KeyEvent.KEYCODE_UNKNOWN && scan > 0) ||
            code > maxKeyCode || name.startsWith("KEYCODE_ACTION_BUTTON") ||
            name.startsWith("KEYCODE_SNAP_KEY")

    val description get() = "Key $code  ·  Scan $scan"
}

internal data class KeyTrial(
    val key: SideKey? = null,
    val presses: Int = 0,
    val lastTime: Long = -1L,
) {
    val confirmed get() = presses >= 2

    fun press(next: SideKey, time: Long, repeat: Int): KeyTrial {
        if (confirmed || repeat != 0 || (lastTime >= 0 && time - lastTime < 450L)) return this
        return KeyTrial(next, if (next == key) presses + 1 else 1, time)
    }
}

internal fun KeyEvent.sideKey(): SideKey? {
    if (flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0 || isPrintingKey || isCanceled) return null
    val key = SideKey(keyCode, scanCode)
    return key.takeIf { it.eligible(KeyEvent.getMaxKeyCode(), KeyEvent.keyCodeToString(keyCode)) }
}

/** Enabled only after two matching presses and a separate confirmation. No global key listener. */
internal object SnapKey {
    private const val STORE = "snap_key"
    private var lastAction = -1L

    fun read(ctx: Context): SideKey? {
        val store = ctx.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        if (!store.contains("code") || !store.contains("scan")) return null
        return SideKey(store.getInt("code", 0), store.getInt("scan", 0))
    }

    fun save(ctx: Context, key: SideKey?) {
        ctx.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit {
            clear()
            if (key != null) {
                putInt("code", key.code)
                putInt("scan", key.scan)
            }
        }
    }

    fun handle(ctx: Context, event: KeyEvent, action: () -> Unit): Boolean {
        val key = event.sideKey() ?: return false
        if (key != read(ctx)) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            (lastAction < 0L || event.eventTime - lastAction >= 450L)) {
            lastAction = event.eventTime
            action()
        }
        return true
    }
}
