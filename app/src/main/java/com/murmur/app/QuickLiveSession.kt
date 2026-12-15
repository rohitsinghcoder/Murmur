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
    var cancelled = false
        private set
    var copyRequested = false
        private set
    var copied = false
        private set

    fun accepts(identifier: String?) = !cancelled && identifier == token

    fun requestFinish(phase: Phase): Boolean {
        if (cancelled || copyRequested || phase != Phase.Listening) return false
        copyRequested = true
        return true
    }

    fun cancel() {
        cancelled = true
        copyRequested = false
        copied = false
    }

    fun canCopy(locked: Boolean) = copyRequested && !cancelled && !locked && !copied

    fun copyIfRequested(locked: Boolean, write: () -> Unit): Boolean {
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
    private var recorder: QuickDictateActivity?,
    private val trace: SnapTrace?,
) {
    private val manager = service.getSystemService(NotificationManager::class.java)
    private val token = SystemClock.elapsedRealtimeNanos().toString()
    private val finishAction = service.packageName + ".FINISH_QUICK"
    private val cancelAction = service.packageName + ".CANCEL_QUICK"
    private var job: Job? = null
    private var registered = false
    private var posted = false
    private var processing = false
    private var confirmCopy = false
    private var timerOrigin = 0L
    private var startElapsed = 0L
    private var stoppedDuration: Long? = null
    private val actions = LiveAlertControls(token)
    val detached get() = recorder == null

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
        job = CoroutineScope(Dispatchers.Main).launch {
            try {
                if (LiveAlerts.access(service) != LiveAlerts.Access.Ready) return@launch
                LiveAlerts.cancelPreview(service)
                service.registerReceiver(controls, IntentFilter().apply {
                    addAction(finishAction)
                    addAction(cancelAction)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }, Context.RECEIVER_NOT_EXPORTED)
                registered = true
                startElapsed = started
                timerOrigin = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - started)
                if (!post(AlertStage.Listening)) return@launch
                posted = true
                SnapMetrics.markPosted(SystemClock.uptimeMillis())
                trace?.let { it.posted = it.elapsed() }
                // Check early, retaining the original 120, 300 and 600 ms fallback checks.
                // Never close the activity on eligibility alone.
                val promoted = listOf(16L, 16L, 88L, 180L, 300L).any { pause ->
                    delay(pause)
                    LiveAlerts.promoted(service, LiveAlerts.RECORDING)
                }
                if (!promoted || actions.cancelled || Murmur.state.value.recordingStartedAt != started ||
                    Murmur.state.value.phase != Phase.Listening ||
                    recorder?.releaseToAlert() != true) return@launch
                recorder = null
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
        if (service.liveSession !== this) return
        service.liveSession = null
        job?.cancel()
        if (registered) service.unregisterReceiver(controls)
        if (posted) service.finishLiveAlert(confirmCopy)
        if (detached) trace?.persist(service.applicationContext)
        recorder?.showRecorderControls()
    }

    fun finish(eventMs: Long = -1L): String {
        if (service.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return "locked"
        if (!actions.requestFinish(Murmur.state.value.phase)) return "already_finishing"
        trace?.finish(eventMs, SystemClock.uptimeMillis())
        val activity = recorder
        if (activity != null) activity.finishRecording() else service.finish()
        return "finishing"
    }

    fun onFinishRequested() {
        actions.requestFinish(Murmur.state.value.phase)
        trace?.finish(-1L, SystemClock.uptimeMillis())
        if (stoppedDuration == null) stoppedDuration = SystemClock.elapsedRealtime() - startElapsed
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
        actions.cancel()
        recorder?.exitRecorder() ?: service.cancel()
    }

    fun deliver(text: String) {
        if (actions.cancelled || actions.copied || text.isBlank()) return
        val activity = recorder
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
        val cancel = action(cancelAction)
        val notification = builder
            .setTimeoutAfter(LiveAlerts.RECORDING_TIMEOUT_MS)
            .setDeleteIntent(cancel)
            .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
            .setContentIntent(PendingIntent.getActivity(service, 0, Intent(service, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE))
            .build()
        if (!notification.hasPromotableCharacteristics()) return false
        manager.notify(LiveAlerts.RECORDING, notification)
        true
    }.getOrDefault(false)
}
