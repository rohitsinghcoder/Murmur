package com.murmur.app

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.RequiresApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** A late action from a previous notification must never affect the next microphone session. */
internal class LiveAlertControls(private val token: String) {
    @Volatile var cancelled = false
        private set
    @Volatile var closed = false
        private set
    @Volatile var copyRequested = false
        private set
    @Volatile var copied = false
        private set

    @Synchronized fun accepts(identifier: String?) = !cancelled && !closed && identifier == token

    @Synchronized fun requestFinish(phase: Phase): Boolean {
        if (cancelled || closed || copyRequested || phase != Phase.Listening) return false
        copyRequested = true
        return true
    }

    @Synchronized fun close() {
        closed = true
    }

    @Synchronized fun cancel() {
        cancelled = true
        copyRequested = false
        copied = false
    }

    @Synchronized fun canCopy(locked: Boolean) = copyRequested && !cancelled && !locked && !copied

    @Synchronized fun copyIfRequested(locked: Boolean, write: () -> Unit): Boolean {
        if (!canCopy(locked)) return false
        write()
        copied = true
        return true
    }
}

internal enum class RecorderMode {
    Bottom, System, Custom;

    companion object {
        fun selected(enabled: Boolean, system: Boolean) = when {
            !enabled -> Bottom
            system -> System
            else -> Custom
        }
    }
}

internal fun frozenTimer(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1000
    return (seconds / 60).toString().padStart(2, '0') + ":" + (seconds % 60).toString().padStart(2, '0')
}

private enum class AlertStage { Listening, Transcribing }

/** Main-thread ownership of one Quick Dictate recording. No user text is stored in the alert. */
internal class QuickLiveSession(
    private val service: DictationService,
    @Volatile private var recorder: QuickDictateActivity?,
    private val trace: SnapTrace?,
) {
    private val manager = service.getSystemService(NotificationManager::class.java)
    private val token = SystemClock.elapsedRealtimeNanos().toString()
    private val finishAction = service.packageName + ".FINISH_QUICK"
    private val cancelAction = service.packageName + ".CANCEL_QUICK"
    private val cancelIntent by lazy { action(cancelAction) }
    private val stateLock = Any()
    private var closed = false
    private var boundSessionId = 0L
    private var job: Job? = null
    private var registered = false
    private var posted = false
    private var processing = false
    private var confirmCopy = false
    private var timerOrigin = 0L
    @Volatile private var startElapsed = 0L
    @Volatile private var stoppedDuration: Long? = null
    private val actions = LiveAlertControls(token)
    val detached get() = synchronized(stateLock) { !closed && recorder == null }

    fun bindServiceSession(sessionId: Long) {
        synchronized(stateLock) { boundSessionId = sessionId }
    }

    fun ownsSession(sessionId: Long): Boolean =
        synchronized(stateLock) { !closed && boundSessionId != 0L && boundSessionId == sessionId }

    private val controls = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (service.liveSession !== this@QuickLiveSession) return
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                cancel()
            } else if (actions.accepts(intent.identifier)) {
                when (intent.action) {
                    finishAction -> finish()
                    cancelAction -> cancel()
                }
            }
        }
    }

    @RequiresApi(36)
    fun begin() {
        val started = Murmur.state.value.recordingStartedAt ?: return close()
        startElapsed = started
        // Main.immediate posts the Live Alert synchronously during onCreate instead of waiting
        // behind ActivityThread's onCreate -> onStart -> onResume -> addView pipeline.
        job = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            try {
                if (LiveAlerts.access(service) != LiveAlerts.Access.Ready) return@launch
                LiveAlerts.cancelPreview(service)
                service.registerReceiver(controls, IntentFilter().apply {
                    addAction(finishAction)
                    addAction(cancelAction)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }, Context.RECEIVER_NOT_EXPORTED)
                registered = true
                timerOrigin = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - started)
                if (!post(AlertStage.Listening)) return@launch
                posted = true
                SnapMetrics.markPosted(SystemClock.uptimeMillis())
                trace?.let { it.posted = it.elapsed() }
                // Fine-grained exponential promotion checks across the same 600 ms total budget:
                // catches ColorOS FLAG_PROMOTED_ONGOING as soon as it lands (~4-12 ms) while
                // keeping full fallback reliability and keeping getActiveNotifications() off main.
                var promoted = false
                for (pause in PROMOTION_POLL_MS) {
                    delay(pause)
                    if (withContext(Dispatchers.IO) { LiveAlerts.promoted(service, LiveAlerts.RECORDING) }) {
                        promoted = true
                        break
                    }
                }
                if (!promoted || actions.cancelled || actions.copyRequested ||
                    Murmur.state.value.recordingStartedAt != started ||
                    Murmur.state.value.phase != Phase.Listening ||
                    recorder?.releaseToAlert() != true) return@launch
                synchronized(stateLock) {
                    if (closed) return@launch
                    recorder = null
                }
                SnapMetrics.markHandoff(SystemClock.uptimeMillis())
                trace?.let { it.handoff = it.elapsed() }
                var end = Murmur.state.first { it.recordingStartedAt != started || it.phase != Phase.Listening }
                if (end.recordingStartedAt == started && end.phase == Phase.Finishing) {
                    showProcessing()
                    end = awaitEnd(started)
                }
                if (!actions.cancelled && end.error != null) {
                    toast(if (end.error == "Didn't catch any words") "Didn't catch any words"
                        else "Dictation failed. Open Murmur for details.")
                }
                confirmCopy = actions.copied && end.phase == Phase.Ready && end.error == null
            } catch (e: SecurityException) {
                if (detached) cancel()
            } finally {
                close()
            }
        }
    }

    fun close() {
        val wasDetached: Boolean
        val activity: QuickDictateActivity?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            actions.close()
            wasDetached = recorder == null
            activity = recorder
            // Failed promotion still delivers through session::deliver to this activity.
        }
        if (service.liveSession === this) service.liveSession = null
        job?.cancel()
        if (registered) service.unregisterReceiver(controls)
        if (posted) service.finishLiveAlert(confirmCopy)
        if (wasDetached) trace?.persist(service.applicationContext)
        activity?.showRecorderControls()
    }

    fun finish(eventMs: Long = -1L): String {
        if (service.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return "locked"
        return finishUnlocked(eventMs)
    }

    /** Fast Binder-thread finish called by [SnapBridge] after verifying the keyguard is unlocked. */
    fun finishFromBridge(eventMs: Long = -1L): String = finishUnlocked(eventMs)

    private fun finishUnlocked(eventMs: Long): String {
        val targetSessionId: Long
        val activityToNotify: QuickDictateActivity?
        synchronized(stateLock) {
            if (closed || service.liveSession !== this) return "stale"
            if (boundSessionId == 0L || !service.isSessionActive(boundSessionId)) return "stale"
            if (!actions.requestFinish(Murmur.state.value.phase)) return "already_finishing"
            targetSessionId = boundSessionId
            activityToNotify = recorder
        }
        trace?.finish(eventMs, SystemClock.uptimeMillis())
        if (activityToNotify != null) {
            service.mainExecutor.execute {
                val stillAttached = synchronized(stateLock) { !closed && recorder === activityToNotify }
                if (stillAttached && !activityToNotify.isFinishing && !activityToNotify.isDestroyed) {
                    activityToNotify.finishRecording()
                } else {
                    // Handoff completed before this runnable ran -> finish our bound session directly.
                    service.finishSession(targetSessionId)
                }
            }
        } else {
            if (!service.finishSession(targetSessionId)) return "stale"
        }
        return "finishing"
    }

    fun onFinishRequested() {
        synchronized(stateLock) {
            if (closed || service.liveSession !== this) return
            actions.requestFinish(Murmur.state.value.phase)
        }
        trace?.finish(-1L, SystemClock.uptimeMillis())
        if (stoppedDuration == null && startElapsed > 0L) {
            stoppedDuration = SystemClock.elapsedRealtime() - startElapsed
        }
        // Let the signed IPC call return before updating System UI.
        service.mainExecutor.execute {
            if (service.liveSession === this && android.os.Build.VERSION.SDK_INT >= 36) showProcessing()
        }
    }

    @RequiresApi(36)
    private fun showProcessing() {
        if (detached && posted && !processing && !actions.cancelled) {
            processing = post(AlertStage.Transcribing)
        }
    }

    private fun cancel() {
        val targetSessionId: Long
        val activity: QuickDictateActivity?
        synchronized(stateLock) {
            actions.cancel()
            targetSessionId = boundSessionId
            activity = recorder
        }
        if (activity != null) activity.exitRecorder()
        else if (targetSessionId != 0L) service.cancelSession(targetSessionId)
    }

    fun deliver(text: String) {
        if (actions.cancelled || actions.copied || text.isBlank()) return
        val activity = synchronized(stateLock) { if (closed && recorder == null) return else recorder }
        if (activity != null) return activity.receiveText(text)
        val locked = service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        runCatching { actions.copyIfRequested(locked) { copyText(service, text) } }
            .onSuccess { copied ->
                if (copied) trace?.let { it.copied = it.sinceStop() }
                else toast("Recording ended. Find your dictation in Murmur history.")
            }
            .onFailure { toast("Copy failed. Open Murmur history.") }
    }

    private fun toast(message: String) = Toast.makeText(service, message, Toast.LENGTH_SHORT).show()

    private fun action(name: String) = PendingIntent.getBroadcast(service, 0,
        Intent(name).setPackage(service.packageName).setIdentifier(token), PendingIntent.FLAG_IMMUTABLE)

    private suspend fun awaitEnd(started: Long) =
        Murmur.state.first { it.recordingStartedAt != started || !it.phase.isActive }

    @RequiresApi(36)
    private fun post(stage: AlertStage): Boolean = runCatching {
        if (service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            return false
        val builder = when (stage) {
            AlertStage.Listening -> LiveAlerts.builder(service, "Listening", "Press Snap Key again or tap Finish & copy.")
                .setWhen(timerOrigin)
                .setUsesChronometer(true)
                .addAction(Notification.Action.Builder(null, "Finish & copy", action(finishAction)).build())
            AlertStage.Transcribing -> LiveAlerts.builder(service, "Transcribing…", "Quick Dictate")
                .setShowWhen(false)
                .setShortCriticalText(frozenTimer(stoppedDuration ?: (SystemClock.elapsedRealtime() - startElapsed)))
        }
        val cancel = cancelIntent
        val notification = builder
            .setTimeoutAfter(LiveAlerts.RECORDING_TIMEOUT_MS)
            .setDeleteIntent(cancel)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .setContentIntent(LiveAlerts.mainIntent(service))
            .build()
        if (!notification.hasPromotableCharacteristics()) return false
        manager.notify(LiveAlerts.RECORDING, notification)
        true
    }.getOrDefault(false)

    companion object {
        // Total budget = 600 ms, identical ceiling to the legacy schedule with 4 ms early detection.
        private val PROMOTION_POLL_MS = longArrayOf(4L, 4L, 8L, 8L, 12L, 16L, 24L, 34L, 50L, 70L, 110L, 130L, 130L)
    }
}
