package com.murmur.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Icon
import java.io.ByteArrayOutputStream
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap

/** Only fixed status strings go to System UI. Never include transcript, provider errors or levels. */
internal object LiveAlerts {
    const val CHANNEL = "quick_dictate"
    const val PREVIEW = 2
    // Never replace the foreground service notification or the mic-off preview.
    const val RECORDING = 3
    // Safety net if the process dies during a recording (up to 5 minutes) or transcription.
    const val RECORDING_TIMEOUT_MS = 10 * 60_000L
    const val CONFIRMATION_MS = 750L
    // Heavy check with text presentation, so the timer slot doesn't get a boxed emoji.
    const val CHECK = "\u2714\uFE0E"
    private const val SUCCESS_COLOR = 0xFF50E58F.toInt()
    private const val PREVIEW_MS = 12_000L
    private val previewHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var previewActive = false
    @Volatile private var channelCreated = false
    @Volatile private var smallIcon: Icon? = null
    @Volatile private var mainPendingIntent: PendingIntent? = null
    @Volatile private var previewPendingIntent: PendingIntent? = null

    enum class Access { Unsupported, NotificationsOff, ChannelOff, PromotionOff, Ready }

    fun access(ctx: Context): Access {
        if (Build.VERSION.SDK_INT < 36) return Access.Unsupported
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return Access.NotificationsOff
        val channel = nm.getNotificationChannel(CHANNEL)
        channelCreated = channel != null
        return when {
            channel != null && channel.importance <= NotificationManager.IMPORTANCE_MIN -> Access.ChannelOff
            !runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false) -> Access.PromotionOff
            else -> Access.Ready
        }
    }

    // The expanded card can display the entire adaptive background, including its square corners.
    // Bake in a circular mask compressed as ~2 KB PNG (Icon.createWithData) instead of an 83 KB
    // uncompressed ARGB_8888 Binder bitmap payload on every notification post/update.
    @Volatile private var roundBadge: Icon? = null

    fun warmBadge(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 36 && roundBadge == null) {
            runCatching {
                val app = ctx.applicationContext ?: ctx
                mainIntent(app)
                launcherSmallIcon(app)
                expandedBadge(app)
            }
        }
    }

    internal fun mainIntent(ctx: Context): PendingIntent {
        mainPendingIntent?.let { return it }
        val appCtx = ctx.applicationContext ?: ctx
        return PendingIntent.getActivity(
            appCtx, 0, Intent(appCtx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        ).also { mainPendingIntent = it }
    }

    private fun previewIntent(ctx: Context): PendingIntent {
        previewPendingIntent?.let { return it }
        val appCtx = ctx.applicationContext ?: ctx
        return PendingIntent.getActivity(
            appCtx, PREVIEW, Intent(appCtx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        ).also { previewPendingIntent = it }
    }

    private fun launcherSmallIcon(ctx: Context): Icon {
        smallIcon?.let { return it }
        val appCtx = ctx.applicationContext ?: ctx
        return Icon.createWithResource(appCtx, R.mipmap.ic_launcher).also { smallIcon = it }
    }

    private fun expandedBadge(ctx: Context): Icon {
        roundBadge?.let { return it }
        synchronized(this) {
            roundBadge?.let { return it }
            val appCtx = ctx.applicationContext ?: ctx
            val size = 144
            val bitmap = createBitmap(size, size)
            try {
                val canvas = Canvas(bitmap)
                val radius = size / 2f
                canvas.drawCircle(radius, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = appCtx.getColor(R.color.ic_bg)
                })
                val inset = (size * AdaptiveIconDrawable.getExtraInsetFraction()).toInt()
                requireNotNull(appCtx.getDrawable(R.drawable.ic_launcher_fg)).apply {
                    setBounds(-inset, -inset, size + inset, size + inset)
                    draw(canvas)
                }
                val pngOut = ByteArrayOutputStream(4096)
                val icon = if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)) {
                    val bytes = pngOut.toByteArray()
                    Icon.createWithData(bytes, 0, bytes.size)
                } else {
                    Icon.createWithBitmap(bitmap.copy(Bitmap.Config.ARGB_8888, false))
                }
                roundBadge = icon
                return icon
            } finally {
                bitmap.recycle()
            }
        }
    }

    @RequiresApi(36)
    fun builder(ctx: Context, title: CharSequence, detail: String): Notification.Builder {
        if (!channelCreated) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(
                    CHANNEL, "Quick Dictate", NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                })
            }
            channelCreated = true
        }
        return Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(launcherSmallIcon(ctx))
            .setLargeIcon(expandedBadge(ctx))
            .setContentTitle(title)
            .setContentText(detail)
            .setColor(0xFFFF885F.toInt())
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                // The API 36.0 SDK lacks setRequestPromotedOngoing. This is its documented extra.
                extras.putBoolean("android.requestPromotedOngoing", true)
            }
    }

    @RequiresApi(36)
    fun promoted(ctx: Context, id: Int, cancel: PendingIntent? = null): Boolean = runCatching {
        ctx.getSystemService(NotificationManager::class.java).activeNotifications.any {
            it.id == id && it.notification.channelId == CHANNEL &&
                (cancel == null || it.notification.deleteIntent == cancel) &&
                it.notification.flags and Notification.FLAG_PROMOTED_ONGOING != 0
        }
    }.getOrDefault(false)

    @RequiresApi(36)
    fun showConfirmation(ctx: Context, id: Int): Boolean = runCatching {
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            return false
        // ColorOS may display either field. Only the expanded title accepts a color span.
        // Send a single update so the system can resize the pill in one transition.
        val title = SpannableString(CHECK).apply {
            setSpan(ForegroundColorSpan(SUCCESS_COLOR), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val preview = id == PREVIEW
        val notification = builder(ctx, title, if (preview) "Preview complete · Mic off" else "Ready to paste")
            .setColor(SUCCESS_COLOR)
            .setShowWhen(false)
            .setShortCriticalText(CHECK)
            .setContentIntent(if (preview) previewIntent(ctx) else mainIntent(ctx))
            .setTimeoutAfter(CONFIRMATION_MS)
            .build()
        if (!notification.hasPromotableCharacteristics()) return false
        ctx.getSystemService(NotificationManager::class.java).notify(id, notification)
        true
    }.getOrDefault(false)

    fun cancelPreview(ctx: Context) {
        if (!previewActive) return
        previewActive = false
        previewHandler.removeCallbacksAndMessages(null)
        ctx.getSystemService(NotificationManager::class.java).cancel(PREVIEW)
    }

    @RequiresApi(36)
    fun preview(ctx: Context) {
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        previewHandler.removeCallbacksAndMessages(null)
        previewActive = true
        val app = ctx.applicationContext
        val duration = PREVIEW_MS - CONFIRMATION_MS
        val notification = builder(ctx, "Live Alert preview", "Microphone off · Ends in 12 seconds")
            .setWhen(System.currentTimeMillis() + duration)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(PREVIEW_MS)
            .setContentIntent(previewIntent(ctx))
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(PREVIEW, notification)
        previewHandler.postDelayed({
            previewActive = false
            if (promoted(app, PREVIEW)) showConfirmation(app, PREVIEW)
        }, duration)
    }
}

@Composable
internal fun LiveAlertSetting(resume: Int, previewPill: () -> Unit) {
    val ctx = LocalContext.current
    var enabled by remember { mutableStateOf(Prefs.liveAlerts(ctx)) }
    var system by remember { mutableStateOf(Prefs.systemPill(ctx)) }
    var refresh by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Quick Dictate Live Alerts", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
        Switch(enabled, { on ->
            Prefs.setLiveAlerts(ctx, on)
            enabled = on
            if (!on) LiveAlerts.cancelPreview(ctx)
            else if (system && Build.VERSION.SDK_INT >= 36 &&
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        })
    }
    if (!enabled) {
        Caption("Use an expandable alert for Snap Key and Quick Dictate. Turn it off to keep the bottom recorder.")
        return
    }
    if (Build.VERSION.SDK_INT >= 36) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(system, {
                system = true
                Prefs.setSystemPill(ctx, true)
                if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }, { Text("System Live Alert") })
            FilterChip(!system, {
                system = false
                Prefs.setSystemPill(ctx, false)
                LiveAlerts.cancelPreview(ctx)
            }, { Text("Murmur pill") })
        }
    }
    if (!system || Build.VERSION.SDK_INT < 36) {
        Caption("A live waveform appears below the status bar. Tap it to expand the recorder. Murmur stays in front until you finish.")
        TextButton(onClick = previewPill) { Text("Preview Murmur pill · Mic off") }
        return
    }
    val access = remember(resume, refresh) { LiveAlerts.access(ctx) }
    Caption(when (access) {
        LiveAlerts.Access.Unsupported -> "System Live Alerts require Android 16 or later."
        LiveAlerts.Access.NotificationsOff -> "Allow notifications for system Live Alerts. Until then, use the bottom recorder."
        LiveAlerts.Access.ChannelOff -> "Enable Quick Dictate notifications for system Live Alerts. The bottom recorder will appear until then."
        LiveAlerts.Access.PromotionOff -> "Allow Live Updates in notification settings. On OnePlus, turn on “Show Live Updates on Live Alerts”."
        LiveAlerts.Access.Ready -> "Your phone arranges the alert alongside music and status icons. Tap it for controls or press Snap Key again to finish and copy."
    })
    if (access == LiveAlerts.Access.Ready) {
        TextButton(onClick = {
            runCatching {
                LiveAlerts.preview(ctx)
                // ColorOS suppresses the capsule while its own app is in the foreground.
                ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
            }.onFailure {
                Toast.makeText(ctx, "Couldn’t show the preview. Check notifications.", Toast.LENGTH_SHORT).show()
            }
        }) { Text("Preview on Home · 12s · Mic off") }
    } else {
        TextButton(onClick = {
            val action = when (access) {
                LiveAlerts.Access.PromotionOff -> Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS
                LiveAlerts.Access.ChannelOff -> Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                else -> Settings.ACTION_APP_NOTIFICATION_SETTINGS
            }
            fun open(target: String) = runCatching {
                ctx.startActivity(Intent(target).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, LiveAlerts.CHANNEL))
            }.isSuccess
            if (!open(action) && !open(Settings.ACTION_APP_NOTIFICATION_SETTINGS)) {
                Toast.makeText(ctx, "Open Murmur Beta’s notification settings.", Toast.LENGTH_SHORT).show()
            }
        }) { Text("Notification settings") }
    }
}
