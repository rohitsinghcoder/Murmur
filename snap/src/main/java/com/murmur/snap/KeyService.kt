package com.murmur.snap

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.provider.Settings
import java.io.FileDescriptor
import java.io.InputStream
import java.io.PrintWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class KeyService : Service() {
    enum class State { Off, Authorizing, Listening }

    companion object {
        const val APP = "com.murmur.app.beta"
        private val BRIDGE_URI = Uri.parse("content://$APP.snap")
        private const val CHANNEL = "button"
        private const val STOP = "com.murmur.snap.STOP"
        private const val NOTE = 35
        @Volatile var state = State.Off
            private set
        val active: Boolean
            get() = state == State.Listening
        @Volatile var count = 0
            private set
        @Volatile var launches = 0
            private set
        @Volatile var finishes = 0
            private set
        @Volatile var lastTrigger = "none"
            private set
        @Volatile var lastDetectMs = -1L
            private set
        @Volatile var lastDispatchMs = -1L
            private set
        @Volatile var lastBridgeStatus = "none"
            private set
        @Volatile var message = "Off"
            private set

        fun paired(ctx: Context) = ctx.packageManager.checkSignatures(ctx.packageName, APP) ==
            PackageManager.SIGNATURE_MATCH && ctx.checkSelfPermission("$APP.permission.SNAP") ==
            PackageManager.PERMISSION_GRANTED
        fun logsAllowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_LOGS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private val main = Handler(Looper.getMainLooper())
    private val sequence = AtomicLong(0L)
    private var lastPressElapsed = -1L
    @Volatile private var lastLaunch = "none"
    @Volatile private var lastFinish = "none"
    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread({
            AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_URGENT_DISPLAY)
            r.run()
        }, "murmur-key-dispatch").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    @Volatile private var reader: Process? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            shutdown("Off")
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        closed = false
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Snap Key", NotificationManager.IMPORTANCE_LOW))
        count = 0
        launches = 0
        finishes = 0
        lastTrigger = "none"
        lastDetectMs = -1L
        lastDispatchMs = -1L
        lastBridgeStatus = "none"
        state = State.Authorizing
        message = "Confirming log access — tap Allow if prompted"
        startForeground(NOTE, notification())
        if (!paired(this) || !logsAllowed(this) || !Settings.canDrawOverlays(this)) {
            shutdown("Check setup and try again")
            return START_NOT_STICKY
        }
        running = true
        // Keep speculative work out of the real key dispatch queue.
        Thread({ warmUpTarget() }, "murmur-key-warm").apply { isDaemon = true }.start()
        Thread({ observe() }, "murmur-key").start()
        return START_NOT_STICKY
    }

    private fun warmUpTarget() {
        if (closed || !paired(this)) return
        runCatching { contentResolver.call(BRIDGE_URI, "warmup", null, null) }
    }

    private fun drainSilently(stream: InputStream) {
        Thread({
            runCatching {
                val buf = ByteArray(512)
                while (stream.read(buf) >= 0) {
                    // Discard stderr so child process pipes never stall; never log or retain text.
                }
            }
        }, "murmur-key-err").apply { isDaemon = true }.start()
    }

    /**
     * Verifies that Android's LogcatManagerService actually granted system-UID log access
     * (and did not silently downgrade logcat to self-only logs during a 60s decline cooldown).
     */
    private fun verifySystemLogAccess(): Pair<Boolean, Long> {
        val started = SystemClock.uptimeMillis()
        var probe: Process? = null
        return try {
            val p = ProcessBuilder("/system/bin/logcat", "-v", "brief", "-v", "uid", "-b", "system", "-d", "-t", "1").start()
            probe = p
            reader = p
            if (closed) {
                p.destroy()
                return false to (SystemClock.uptimeMillis() - started)
            }
            drainSilently(p.errorStream)
            val myUid = AndroidProcess.myUid()
            var confirmed = false
            p.inputStream.bufferedReader().use { input ->
                while (!closed) {
                    val line = input.readLine() ?: break
                    if (SnapPress.isSystemLogLine(line, myUid)) confirmed = true
                }
            }
            p.waitFor(2, TimeUnit.SECONDS)
            confirmed to (SystemClock.uptimeMillis() - started)
        } catch (_: Exception) {
            false to (SystemClock.uptimeMillis() - started)
        } finally {
            probe?.destroy()
            if (reader === probe) reader = null
        }
    }

    private fun observe() {
        AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_URGENT_DISPLAY)
        var exitMessage = "Listening stopped. Reopen and allow log access."
        try {
            val (approved, elapsedMs) = verifySystemLogAccess()
            if (closed) return
            if (!approved) {
                exitMessage = if (elapsedMs < 2000L) {
                    "Android blocked log access (likely a 60s cooldown after a missed prompt). Wait 60s, stay on this screen, and tap Start listening again."
                } else {
                    "Log access was not approved. Stay on this screen, tap Start listening, and tap Allow one-time access."
                }
                return
            }

            // Reuses the fresh LogcatManagerService approval. Match strictly at source.
            val detector = SnapPress(SystemClock.uptimeMillis())
            val process = ProcessBuilder("/system/bin/logcat", "-v", "brief", "-v", "uid",
                "-b", "main,system", "-T", "1", "-e", "KEYCODE_ACTION_BUTTON_CLICK",
                "KEYLOG_PhoneWindowManagerExtImpl:D", "KEYLOG_Notify:D", "*:S").start()
            reader = process
            if (closed) { process.destroy(); return }
            drainSilently(process.errorStream)

            state = State.Listening
            message = "Ready — press Plus Key"
            main.post {
                if (!closed) getSystemService(NotificationManager::class.java).notify(NOTE, notification())
            }

            process.inputStream.bufferedReader().use { input ->
                while (!closed) {
                    val line = input.readLine() ?: break
                    val received = SystemClock.uptimeMillis()
                    val event = detector.parse(line, received)
                    if (event != null) {
                        dispatcher.execute {
                            if (!closed && SystemClock.uptimeMillis() - received < 2500) {
                                dispatchPress(event, received)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Never forward system log text or the process error stream.
        } finally {
            reader?.destroy()
            reader = null
            running = false
            val finalMsg = exitMessage
            main.post { if (!closed) shutdown(finalMsg) }
        }
    }

    private fun dispatchPress(event: PressEvent, receivedMs: Long) {
        if (!getSystemService(PowerManager::class.java).isInteractive ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        if (!Settings.canDrawOverlays(this) || !paired(this) || !logsAllowed(this)) {
            main.post { if (!closed) shutdown("Permission or pairing changed") }
            return
        }
        val checked = SystemClock.uptimeMillis()
        val now = SystemClock.elapsedRealtime()
        val idle = when {
            lastPressElapsed < 0L -> -1L
            now - lastPressElapsed >= 30 * 60_000L -> 1L
            else -> 0L
        }
        lastPressElapsed = now
        val seq = sequence.incrementAndGet()
        count++
        lastTrigger = if (event.isDown) "down" else "up"
        lastDetectMs = (receivedMs - event.eventMs).coerceAtLeast(0L)

        val extras = Bundle().apply {
            putLong("seq", seq)
            putLong("event_ms", event.eventMs)
        }
        val bridgeStatus = runCatching {
            contentResolver.call(BRIDGE_URI, "snap", null, extras)?.getString("status")
        }.getOrNull()
        val routed = SystemClock.uptimeMillis()
        val timing = "detect=$lastDetectMs checks=${checked - receivedMs} bridge=${routed - checked}"
        lastBridgeStatus = bridgeStatus ?: "fallback"

        val nextMessage = when (bridgeStatus) {
            "finishing", "copied" -> {
                lastFinish = timing
                finishes++
                "Finish sent · $count"
            }
            "already_finishing", "starting", "restarted", "duplicate", "locked" -> {
                "Press received · $count"
            }
            else -> try {
                startActivity(
                    Intent("$APP.SNAP")
                        .setClassName(APP, "com.murmur.app.QuickDictateActivity")
                        .putExtra("press_ms", event.eventMs)
                        .putExtra("press_seq", seq)
                        .putExtra("idle", idle)
                        .putExtra("detect_ms", lastDetectMs)
                        .putExtra("checked_ms", checked - event.eventMs)
                        .putExtra("launch_ms", routed - event.eventMs)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION
                        )
                )
                lastLaunch = "$timing launchCall=${SystemClock.uptimeMillis() - routed}"
                launches++
                "Press received · $count"
            } catch (_: Exception) {
                "Could not open Murmur"
            }
        }
        lastDispatchMs = (SystemClock.uptimeMillis() - receivedMs).coerceAtLeast(0L)
        // The activity reads the status directly. Don't compete with the Live Alert.
        val refreshNotification = nextMessage == "Could not open Murmur" || message == "Could not open Murmur"
        message = nextMessage
        if (refreshNotification) main.post {
            if (!closed) getSystemService(NotificationManager::class.java).notify(NOTE, notification())
        }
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
        running = false
        state = State.Off
        message = status
        reader?.destroy()
        reader = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!closed) shutdown("Off")
        dispatcher.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        writer.println("KeyLaunch $lastLaunch")
        writer.println("KeyFinish $lastFinish")
        writer.println(
            "Murmur Key active=$active state=$state count=$count launches=$launches finishes=$finishes " +
                "trigger=$lastTrigger detectMs=$lastDetectMs dispatchMs=$lastDispatchMs " +
                "bridge=$lastBridgeStatus status=$message"
        )
    }
}
