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
import kotlinx.coroutines.flow.StateFlow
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
 * Leave the native timer alone for fast copies. Only longer waits need a new
 * expanded status. The delay races the result and never delays the checkmark.
 */
internal suspend fun awaitLiveResult(
    state: StateFlow<DictationState>,
    started: Long,
    statusDelayMs: Long = 650L,
    showProcessing: () -> Unit,
): DictationState = coroutineScope {
    fun DictationState.finishing() = recordingStartedAt == started && phase == Phase.Finishing
    val status = launch {
        delay(statusDelayMs)
        if (state.value.finishing()) showProcessing()
    }
    try {
        state.first { !it.finishing() }
    } finally {
        status.cancel()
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
    private var posted = false
    private var confirmCopy = false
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
                posted = true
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
                    end = awaitLiveResult(Murmur.state, started) {
                        if (detached && !actions.cancelled && !actions.copied &&
                            service.liveSession === this@QuickLiveSession &&
                            postTimer(timerOrigin, processing = true)) {
                            trace?.let { it.processing = it.sinceStop() }
                        }
                    }
                }
                confirmCopy = actions.copied && end.phase == Phase.Ready && end.error == null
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
        if (posted) {
            val confirmed = service.finishLiveAlert(wasDetached && confirmCopy && !actions.cancelled)
            trace?.let {
                if (confirmed) it.checkPosted = it.sinceStop() else it.pillOff = it.sinceStop()
            }
        }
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
        // The recorder stops immediately. Only the result observer updates the pill.
    }

    private fun cancel() {
        val targetSessionId: Long
        val activity: QuickDictateActivity?
        synchronized(stateLock) {
            actions.cancel()
            targetSessionId = boundSessionId
            activity = recorder
        }
        if (posted) {
            posted = false
            manager.cancel(LiveAlerts.RECORDING)
            trace?.let { it.pillOff = it.sinceStop() }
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

    @RequiresApi(36)
    private fun postTimer(timerOrigin: Long, processing: Boolean = false): Boolean = runCatching {
        if (service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            return false
        val cancel = cancelIntent
        val builder = if (processing) {
            LiveAlerts.builder(service, "Transcribing…", "Quick Dictate")
        } else {
            LiveAlerts.builder(service, "Listening", "Press Snap Key again or tap Finish & copy.")
                .addAction(Notification.Action.Builder(null, "Finish & copy", action(finishAction)).build())
        }
        // Preserve the exact chronometer and origin until a successful copy. A frozen
        // short-text replacement made ColorOS resize once before the actual tick.
        val notification = builder
            .setWhen(timerOrigin)
            .setUsesChronometer(true)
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
