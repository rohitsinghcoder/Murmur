package com.murmur.snap

import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.ContentProviderClient
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.provider.Settings
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class KeyService : Service() {
    enum class State { Off, Authorizing, Listening }

    companion object {
        const val APP = "com.murmur.app.beta"
        private val BRIDGE_URI = Uri.parse("content://$APP.snap")
        private const val CHANNEL = "button"
        private const val STOP = "com.murmur.snap.STOP"
        private const val NOTE = 35
        private const val UNLOCK_WARMUP_COOLDOWN_MS = 60_000L
        private const val PREREQ_REVERIFY_MS = 60_000L
        private val DEV_NULL = File("/dev/null")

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
        @Volatile internal var stateListener: (() -> Unit)? = null

        @Suppress("DEPRECATION")
        fun paired(ctx: Context) = ctx.packageManager.checkSignatures(ctx.packageName, APP) ==
            PackageManager.SIGNATURE_MATCH && ctx.checkSelfPermission("$APP.permission.SNAP") ==
            PackageManager.PERMISSION_GRANTED
        fun logsAllowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_LOGS) ==
            PackageManager.PERMISSION_GRANTED

        internal fun shouldRetryWithoutUidFilter(
            useUidFilter: Boolean,
            closed: Boolean,
            sawMeaningfulOutput: Boolean,
            livedMs: Long,
            exitCode: Int,
        ): Boolean = useUidFilter && !closed && !sawMeaningfulOutput && livedMs < 1500L && exitCode != 0
    }

    private val main = Handler(Looper.getMainLooper())
    private val sequence = AtomicLong(0L)
    private var lastPressElapsed = -1L
    private var lastUnlockWarmMs = 0L
    @Volatile private var lastPrereqCheckMs = 0L
    @Volatile private var lastLaunch = "none"
    @Volatile private var lastFinish = "none"
    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread({
            AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_URGENT_DISPLAY)
            r.run()
        }, "murmur-key-dispatch").apply { isDaemon = true }
    }
    private val background = Executors.newSingleThreadExecutor { r ->
        Thread({
            AndroidProcess.setThreadPriority(AndroidProcess.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "murmur-key-bg").apply { isDaemon = true }
    }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }
    // Single-owner lifecycle: only [dispatcher] acquires, uses, or closes [dispatchBridgeClient].
    private var dispatchBridgeClient: ContentProviderClient? = null
    private val bridgeInvalidated = AtomicBoolean(false)
    @Volatile private var prereqsValid = false
    @Volatile private var closed = false
    @Volatile private var reader: Process? = null
    @Volatile private var running = false
    private var receiversRegistered = false

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            when (intent.action) {
                Intent.ACTION_USER_PRESENT -> {
                    val now = SystemClock.elapsedRealtime()
                    if (state == State.Listening && prereqsValid && now - lastUnlockWarmMs >= UNLOCK_WARMUP_COOLDOWN_MS) {
                        lastUnlockWarmMs = now
                        submitSafe(background) { warmUpTarget() }
                    }
                }
                Intent.ACTION_PACKAGE_REPLACED, Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_CHANGED -> {
                    if (intent.data?.schemeSpecificPart == APP) {
                        prereqsValid = false
                        invalidateBridgeClientAsync()
                        submitSafe(background) { verifyPrereqsAsync() }
                    }
                }
            }
        }
    }

    private fun submitSafe(executor: ExecutorService, task: () -> Unit) {
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            // Service is shutting down.
        }
    }

    override fun onBind(intent: Intent?) = null

    private fun notifyStateChanged() {
        val listener = stateListener ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) listener()
        else main.post { stateListener?.invoke() }
    }

    private fun updateState(nextState: State, nextMessage: String) {
        state = nextState
        message = nextMessage
        notifyStateChanged()
    }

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
        updateState(State.Authorizing, "Confirming log access — tap Allow if prompted")
        startForeground(NOTE, notification())
        val valid = paired(this) && logsAllowed(this) && Settings.canDrawOverlays(this)
        prereqsValid = valid
        if (valid) lastPrereqCheckMs = SystemClock.elapsedRealtime()
        if (!valid) {
            shutdown("Check setup and try again")
            return START_NOT_STICKY
        }
        registerReceivers()
        running = true
        // Pre-warm the urgent dispatch thread and target app caches before the first press arrives.
        submitSafe(dispatcher) {
            if (bridgeInvalidated.getAndSet(false)) closeOwnedBridgeClient()
        }
        submitSafe(background) { warmUpTarget() }
        Thread({ observe() }, "murmur-key").start()
        return START_NOT_STICKY
    }

    private fun registerReceivers() {
        if (receiversRegistered) return
        val unlockFilter = IntentFilter(Intent.ACTION_USER_PRESENT)
        val pkgFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        runCatching {
            registerReceiver(systemReceiver, unlockFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(systemReceiver, pkgFilter, Context.RECEIVER_NOT_EXPORTED)
            receiversRegistered = true
        }
    }

    private fun unregisterReceivers() {
        if (!receiversRegistered) return
        receiversRegistered = false
        runCatching { unregisterReceiver(systemReceiver) }
    }

    /** Closes the persistent bridge client strictly on its single owner thread ([dispatcher]). */
    private fun closeOwnedBridgeClient() {
        runCatching { dispatchBridgeClient?.close() }
        dispatchBridgeClient = null
    }

    /** Non-blocking invalidation safe to call from main-thread receiver and shutdown paths. */
    private fun invalidateBridgeClientAsync() {
        bridgeInvalidated.set(true)
        submitSafe(dispatcher) { closeOwnedBridgeClient() }
    }

    /** Runs exclusively on [dispatcher]; retries once on a dead provider only. */
    private fun callSnapBridge(extras: Bundle): String? {
        if (closed) return null
        if (bridgeInvalidated.getAndSet(false)) closeOwnedBridgeClient()
        repeat(2) { attempt ->
            if (closed) return null
            val client = dispatchBridgeClient
                ?: contentResolver.acquireUnstableContentProviderClient(BRIDGE_URI)?.also {
                    dispatchBridgeClient = it
                }
                ?: return null
            try {
                return client.call("snap", null, extras)?.getString("status")
            } catch (_: DeadObjectException) {
                closeOwnedBridgeClient()
                if (attempt == 1) return null
            } catch (_: Exception) {
                closeOwnedBridgeClient()
                return null
            }
        }
        return null
    }

    private fun hasValidPrereqs(): Boolean =
        Settings.canDrawOverlays(this) && paired(this) && logsAllowed(this)

    private fun warmUpTarget() {
        if (closed) return
        val ok = hasValidPrereqs()
        prereqsValid = ok
        if (ok) lastPrereqCheckMs = SystemClock.elapsedRealtime()
        if (!ok) {
            main.post { if (!closed) shutdown("Permission or pairing changed") }
            return
        }
        runCatching {
            contentResolver.acquireUnstableContentProviderClient(BRIDGE_URI)?.use { client ->
                if (!closed) client.call("warmup", null, null)
            }
        }
    }

    private fun verifyPrereqsAsync() {
        if (closed) return
        val ok = hasValidPrereqs()
        prereqsValid = ok
        if (ok) lastPrereqCheckMs = SystemClock.elapsedRealtime()
        if (!ok) {
            main.post { if (!closed) shutdown("Permission or pairing changed") }
        }
    }

    private fun destroyProcess(p: Process?) {
        if (p == null) return
        runCatching {
            p.destroy()
            if (p.isAlive && !p.waitFor(50, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
            }
        }
    }

    /**
     * Verifies that Android's LogcatManagerService actually granted system-UID log access
     * (and did not silently downgrade logcat to self-only logs during a 60s decline cooldown).
     * Intentionally omits --uid=1000 so self-only downgrade remains detectable.
     */
    private fun verifySystemLogAccess(): Pair<Boolean, Long> {
        val started = SystemClock.uptimeMillis()
        var probe: Process? = null
        return try {
            val p = ProcessBuilder("/system/bin/logcat", "-v", "brief", "-v", "uid", "-b", "system", "-d", "-t", "1")
                .redirectError(DEV_NULL)
                .start()
            probe = p
            reader = p
            if (closed) {
                destroyProcess(p)
                return false to (SystemClock.uptimeMillis() - started)
            }
            val myUid = AndroidProcess.myUid()
            var confirmed = false
            BufferedReader(InputStreamReader(p.inputStream, Charsets.US_ASCII), 1024).use { input ->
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
            destroyProcess(probe)
            if (reader === probe) reader = null
        }
    }

    private fun startLogcatListener(filterUid1000: Boolean): Process {
        val cmd = ArrayList<String>(16).apply {
            add("/system/bin/logcat")
            add("-v"); add("brief")
            add("-v"); add("uid")
            if (filterUid1000) add("--uid=1000")
            add("-b"); add("main,system")
            add("-T"); add("1")
            add("-e"); add("KEYCODE_ACTION_BUTTON_CLICK")
            add("KEYLOG_PhoneWindowManagerExtImpl:D")
            add("KEYLOG_Notify:D")
            add("*:S")
        }
        return ProcessBuilder(cmd).redirectError(DEV_NULL).start()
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

            // Reuses the fresh LogcatManagerService approval. AOSP logcat applies --uid=1000 after
            // reading from logd (keeping non-system lines off our pipe); fall back automatically if
            // a ROM's logcat rejects --uid=1000 immediately (tolerating leading banner/header lines).
            val myUid = AndroidProcess.myUid()
            var useUidFilter = true
            while (!closed) {
                val startedAt = SystemClock.uptimeMillis()
                val detector = SnapPress(startedAt)
                val process = startLogcatListener(filterUid1000 = useUidFilter)
                reader = process
                if (closed) {
                    destroyProcess(process)
                    return
                }

                if (state != State.Listening) {
                    updateState(State.Listening, "Ready — press Plus Key")
                    main.post {
                        if (!closed) getSystemService(NotificationManager::class.java).notify(NOTE, notification())
                    }
                }

                var sawMeaningfulOutput = false
                BufferedReader(InputStreamReader(process.inputStream, Charsets.US_ASCII), 1024).use { input ->
                    while (!closed) {
                        val line = input.readLine() ?: break
                        val received = SystemClock.uptimeMillis()
                        val event = detector.parse(line, received)
                        if (event != null || SnapPress.isSystemLogLine(line, myUid)) {
                            sawMeaningfulOutput = true
                        }
                        if (event != null && !closed) {
                            submitSafe(dispatcher) {
                                if (!closed && SystemClock.uptimeMillis() - received < 2500) {
                                    dispatchPress(event, received)
                                }
                            }
                        }
                    }
                }
                val livedMs = SystemClock.uptimeMillis() - startedAt
                val exitCode = runCatching { if (process.waitFor(200, TimeUnit.MILLISECONDS)) process.exitValue() else -1 }.getOrDefault(-1)
                destroyProcess(process)
                if (reader === process) reader = null
                if (shouldRetryWithoutUidFilter(useUidFilter, closed, sawMeaningfulOutput, livedMs, exitCode)) {
                    useUidFilter = false
                    continue
                }
                break
            }
        } catch (_: Exception) {
            // Never forward system log text or the process error stream.
        } finally {
            destroyProcess(reader)
            reader = null
            running = false
            val finalMsg = exitMessage
            main.post { if (!closed) shutdown(finalMsg) }
        }
    }

    private fun dispatchPress(event: PressEvent, receivedMs: Long) {
        if (closed) return
        if (!powerManager.isInteractive || keyguardManager.isKeyguardLocked) return
        val now = SystemClock.elapsedRealtime()
        if (!prereqsValid) {
            val ok = hasValidPrereqs()
            prereqsValid = ok
            if (ok) lastPrereqCheckMs = now
            if (!ok) {
                main.post { if (!closed) shutdown("Permission or pairing changed") }
                return
            }
        } else if (now - lastPrereqCheckMs >= PREREQ_REVERIFY_MS) {
            lastPrereqCheckMs = now
            submitSafe(background) { verifyPrereqsAsync() }
        }
        val checked = SystemClock.uptimeMillis()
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

        val extras = Bundle(2).apply {
            putLong("seq", seq)
            putLong("event_ms", event.eventMs)
        }
        val bridgeStatus = runCatching { callSnapBridge(extras) }.getOrNull()
        if (closed) return
        val routed = SystemClock.uptimeMillis()
        val timing = "detect=$lastDetectMs checks=${checked - receivedMs} bridge=${routed - checked}"
        lastBridgeStatus = bridgeStatus ?: "fallback"

        val nextMessage = when (bridgeStatus) {
            "denied" -> {
                prereqsValid = false
                main.post { if (!closed) shutdown("Permission or pairing changed") }
                return
            }
            "finishing", "copied" -> {
                lastFinish = timing
                finishes++
                "Finish sent · $count"
            }
            "already_finishing", "starting", "restarted", "duplicate", "locked" -> {
                "Press received · $count"
            }
            else -> {
                if (closed) return
                if (bridgeStatus == null && !hasValidPrereqs()) {
                    prereqsValid = false
                    main.post { if (!closed) shutdown("Permission or pairing changed") }
                    return
                }
                try {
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
        }
        if (closed) return
        lastDispatchMs = (SystemClock.uptimeMillis() - receivedMs).coerceAtLeast(0L)
        // The activity reads the status directly. Don't compete with the Live Alert.
        val refreshNotification = nextMessage == "Could not open Murmur" || message == "Could not open Murmur"
        message = nextMessage
        notifyStateChanged()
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
        prereqsValid = false
        unregisterReceivers()
        invalidateBridgeClientAsync()
        updateState(State.Off, status)
        destroyProcess(reader)
        reader = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!closed) shutdown("Off")
        invalidateBridgeClientAsync()
        dispatcher.shutdown()
        background.shutdownNow()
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
