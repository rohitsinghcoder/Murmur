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
    @Suppress("DEPRECATION")
    fun tick(ctx: Context) {
        runCatching {
            if (!Prefs.micHaptics(ctx) || ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
            if (Settings.System.getInt(ctx.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 0) return
            val motor = if (Build.VERSION.SDK_INT >= 31) {
                ctx.getSystemService(VibratorManager::class.java).defaultVibrator
            } else ctx.getSystemService(Vibrator::class.java)
            if (!motor.hasVibrator()) return
            val tick = VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            if (Build.VERSION.SDK_INT >= 33) {
                motor.vibrate(tick, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
            } else {
                motor.vibrate(tick, AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            }
        }
    }
}
