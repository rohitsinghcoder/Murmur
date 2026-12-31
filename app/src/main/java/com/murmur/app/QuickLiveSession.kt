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

/**
 * Main thread only. The promoted notification has exactly one layout, the running
 * chronometer. Stop removes it without ever replacing it with text or a smaller icon.
 * Only the existing silent service notification carries the processing controls.
 */
internal class LiveAlertDisplay(
    private val dismissTimer: () -> Unit,
    private val setProcessing: (Boolean) -> Unit,
) {
    private enum class Stage { Listening, Processing, Closed }
    private var stage = Stage.Listening

    fun finish() {
        if (stage != Stage.Listening) return
        stage = Stage.Processing
        dismissTimer()
        setProcessing(true)
    }

    fun close() {
        val previous = stage
        stage = Stage.Closed
        when (previous) {
            Stage.Listening -> dismissTimer()
            Stage.Processing -> setProcessing(false)
            Stage.Closed -> Unit
        }
    }
}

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
    private var display: LiveAlertDisplay? = null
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
                val timerOrigin = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - started)
                if (!postTimer(timerOrigin)) return@launch
                display = LiveAlertDisplay(
                    dismissTimer = {
                        manager.cancel(LiveAlerts.RECORDING)
                        trace?.let { it.pillOff = it.sinceStop() }
                    },
                    setProcessing = { busy ->
                        service.updateQuickStatus(if (busy) cancelIntent else null)
                        if (busy) trace?.let { it.processing = it.sinceStop() }
                    },
                )
                SnapMetrics.markPosted(SystemClock.uptimeMillis())
                trace?.let { it.posted = it.elapsed() }
                // Check immediately, then back off. Only this session's confirmed promotion
                // may release the activity, even after two quick presses.
                val promoted = PROMOTION_POLL_MS.any { pause ->
                    delay(pause)
                    if (actions.copyRequested || actions.cancelled) return@launch
                    LiveAlerts.promoted(service, LiveAlerts.RECORDING, cancelIntent)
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
                trace?.ended(end.error, actions.cancelled)
                if (!actions.cancelled && end.error != null) {
                    toast(if (end.error == NO_WORDS) NO_WORDS
                        else "Dictation failed. Open Murmur for details.")
                }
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
        display?.close()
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
        // The signed companion can finish from a Binder thread. Keep all notification
        // changes on the main thread and discard a queued stop from a retired session.
        service.mainExecutor.execute {
            if (service.liveSession === this) showProcessing()
        }
    }

    private fun showProcessing() {
        if (actions.cancelled) return
        if (detached) display?.finish() else display?.close()
    }

    private fun cancel() {
        val targetSessionId: Long
        val activity: QuickDictateActivity?
        synchronized(stateLock) {
            actions.cancel()
            targetSessionId = boundSessionId
            activity = recorder
        }
        display?.close()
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
    private fun postTimer(timerOrigin: Long): Boolean = runCatching {
        if (service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            return false
        val cancel = cancelIntent
        val notification = LiveAlerts.builder(service, "Listening", "Press Snap Key again or tap Finish & copy.")
            .setWhen(timerOrigin)
            .setUsesChronometer(true)
            .addAction(Notification.Action.Builder(null, "Finish & copy", action(finishAction)).build())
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
        private val PROMOTION_POLL_MS = longArrayOf(0L, 4L, 4L, 8L, 8L, 12L, 16L, 24L, 34L, 50L, 70L, 110L, 130L, 130L)
    }
}
