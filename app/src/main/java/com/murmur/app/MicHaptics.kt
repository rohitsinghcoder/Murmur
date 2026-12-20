package com.murmur.app

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings

/** A user-initiated Quick Dictate start may outlive its activity. Never use notification vibration. */
internal object MicHaptics {
    private val tickEffect by lazy { VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK) }
    private val vibrationAttrs by lazy {
        if (Build.VERSION.SDK_INT >= 33) VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
        else null
    }
    private val legacyAudioAttrs by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
    @Volatile private var hasVibratorCached: Boolean? = null

    @Suppress("DEPRECATION")
    fun tick(ctx: Context) {
        runCatching {
            val appCtx = ctx.applicationContext ?: ctx
            if (!Prefs.micHaptics(appCtx) || appCtx.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
            if (Settings.System.getInt(appCtx.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return
            val motor = if (Build.VERSION.SDK_INT >= 31) {
                appCtx.getSystemService(VibratorManager::class.java).defaultVibrator
            } else appCtx.getSystemService(Vibrator::class.java)
            val present = hasVibratorCached ?: motor.hasVibrator().also { hasVibratorCached = it }
            if (!present) return
            if (Build.VERSION.SDK_INT >= 33) {
                motor.vibrate(tickEffect, vibrationAttrs!!)
            } else {
                motor.vibrate(tickEffect, legacyAudioAttrs)
            }
        }
    }
}
