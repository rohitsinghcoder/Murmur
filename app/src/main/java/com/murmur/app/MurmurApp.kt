package com.murmur.app

import android.app.Application

/**
 * Lightweight Application entrypoint that begins async SharedPreferences and Keystore cache
 * warming before the first Activity or ContentProvider executes on the main thread.
 */
class MurmurApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val appCtx = applicationContext
        DictationService.netPool.execute { runCatching { Prefs.preload(appCtx) } }
        DictationService.diskPool.execute {
            runCatching { LiveAlerts.warmBadge(appCtx) }
            runCatching { SnapArchive.open(appCtx).maintain(appCtx) }
        }
    }
}
