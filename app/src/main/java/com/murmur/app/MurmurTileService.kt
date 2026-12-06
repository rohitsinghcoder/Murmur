package com.murmur.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile for 1-tap Start / Turn off from the notification shade.
 * Uses [QuickStartActivity] (1-frame transparent trampoline) so Android 14+ permits starting
 * the foreground microphone service without pulling the user out of their current app.
 */
class MurmurTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val running = Murmur.state.value.phase != Phase.Off
        if (running) {
            DictationService.stop(this)
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                if (Build.VERSION.SDK_INT >= 29) subtitle = "Off"
                updateTile()
            }
            return
        }
        val intent = Intent(this, QuickStartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this,
                42,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val phase = Murmur.state.value.phase
        val active = phase != Phase.Off
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Murmur"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                !active -> "Off"
                phase == Phase.Loading -> "Loading…"
                Prefs.useCloud(this) -> "Cloud AI"
                else -> "Offline"
            }
        }
        tile.updateTile()
    }
}
