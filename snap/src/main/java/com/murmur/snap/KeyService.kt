package com.murmur.snap

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import java.io.FileDescriptor
import java.io.PrintWriter

class KeyService : Service() {
    companion object {
        const val APP = "com.murmur.app.beta"
        private const val CHANNEL = "button"
        private const val STOP = "com.murmur.snap.STOP"
        private const val NOTE = 35
        var active = false
            private set
        var count = 0
            private set
        var message = "Off"
            private set

        fun paired(ctx: Context) = ctx.packageManager.checkSignatures(ctx.packageName, APP) ==
            PackageManager.SIGNATURE_MATCH && ctx.checkSelfPermission("$APP.permission.SNAP") ==
            PackageManager.PERMISSION_GRANTED
        fun logsAllowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_LOGS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var reader: Process? = null
    private var running = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            shutdown("Off")
            return START_NOT_STICKY
        }
        if (running || closed) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Snap Key", NotificationManager.IMPORTANCE_LOW))
        count = 0
        message = "Waiting for a press"
        startForeground(NOTE, notification())
        if (!paired(this) || !logsAllowed(this) || !Settings.canDrawOverlays(this)) {
            shutdown("Check setup and try again")
            return START_NOT_STICKY
        }
        active = true
        running = true
        Thread({ observe() }, "murmur-key").start()
        return START_NOT_STICKY
    }

    private fun observe() {
        val detector = SnapPress(SystemClock.uptimeMillis())
        try {
            // Match at source. No unfiltered stream, log files, microphone or network access.
            val process = ProcessBuilder("/system/bin/logcat", "-v", "brief", "-v", "uid",
                "-b", "main,system,events", "-T", "1", "-e", "KEYCODE_ACTION_BUTTON_CLICK",
                "KEYLOG_PhoneWindowManagerExtImpl:D", "KEYLOG_Notify:D", "*:S").start()
            reader = process
            if (closed) { process.destroy(); return }
            process.inputStream.bufferedReader().use { input ->
                while (!closed) {
                    val line = input.readLine() ?: break
                    if (detector.accept(line, SystemClock.uptimeMillis())) {
                        val received = SystemClock.uptimeMillis()
                        main.post { if (!closed && SystemClock.uptimeMillis() - received < 1500) pressed() }
                    }
                }
            }
        } catch (_: Exception) {
            // Never forward system log text or the process error stream.
        } finally {
            reader?.destroy()
            main.post { if (!closed) shutdown("Listening stopped. Reopen and allow log access.") }
        }
    }

    private fun pressed() {
        if (!getSystemService(PowerManager::class.java).isInteractive ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        if (!Settings.canDrawOverlays(this) || !paired(this) || !logsAllowed(this)) {
            shutdown("Permission or pairing changed")
            return
        }
        count++
        message = try {
            startActivity(Intent("$APP.SNAP").setClassName(APP, "com.murmur.app.QuickDictateActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            "Press received · $count"
        } catch (_: Exception) { "Could not open Murmur" }
        getSystemService(NotificationManager::class.java).notify(NOTE, notification())
    }

    private fun notification(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val show = PendingIntent.getActivity(this, 0, Intent(this, KeyActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, KeyService::class.java).setAction(STOP), flags)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Murmur Key")
            .setContentText(message)
            .setOnlyAlertOnce(true)
            .setContentIntent(show)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun shutdown(status: String) {
        closed = true
        active = false
        message = status
        reader?.destroy()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!closed) shutdown("Off")
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        writer.println("Murmur Key active=$active count=$count status=$message")
    }
}
