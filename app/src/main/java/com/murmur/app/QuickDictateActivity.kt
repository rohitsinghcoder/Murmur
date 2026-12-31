package com.murmur.app

import android.Manifest
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

private class FrozenHolder<T>(var value: T)

internal fun canCopyAttached(
    exiting: Boolean,
    finishing: Boolean,
    hasFocus: Boolean,
    keyguardLocked: Boolean,
    text: String,
): Boolean = !exiting && !finishing && hasFocus && !keyguardLocked && text.isNotBlank()

internal enum class DeferredStartOutcome { WaitNative, ShowFallback, ExitLocked, KeepPending }

internal fun resolveDeferredStartOutcome(
    hasDeferredUi: Boolean,
    waiting: Boolean,
    promotionPending: Boolean,
    keyguardLocked: Boolean,
): DeferredStartOutcome = when {
    !hasDeferredUi || promotionPending -> DeferredStartOutcome.KeepPending
    keyguardLocked -> DeferredStartOutcome.ExitLocked
    waiting -> DeferredStartOutcome.WaitNative
    else -> DeferredStartOutcome.ShowFallback
}

/** Transient recorder launched by the tile, an in-app button or the signed companion. */
class QuickDictateActivity : ComponentActivity() {
    companion object {
        const val EXTRA_PRESS_MS = "press_ms"
        const val EXTRA_PRESS_SEQ = "press_seq"
        private const val DIM_AMOUNT = 0.45f

        @Volatile
        internal var activeInstance: QuickDictateActivity? = null
            private set
    }

    private var waiting by mutableStateOf(false)
    private var recording by mutableStateOf(false)
    private var copying by mutableStateOf(false)
    private var exiting by mutableStateOf(false)
    private var result by mutableStateOf<String?>(null)
    private var problem by mutableStateOf<String?>(null)
    private var focused by mutableStateOf(false)
    private var pendingStartOnFocus = false
    private var stopped = false
    private var mode = RecorderMode.Bottom
    private val useSystemAlert get() = mode == RecorderMode.System
    private val useCustomPill get() = mode == RecorderMode.Custom
    private var promotionPending by mutableStateOf(false)
    private var deferredUi: (() -> Unit)? = null
    private var nativeStartJob: Job? = null
    private var expanded by mutableStateOf(false)
    private var trace: SnapTrace? = null
    private var lastSignalSeq = -1L
    private var lastSignalMs = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        val createdAt = SystemClock.uptimeMillis()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.quick_enter, R.anim.quick_enter)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.quick_enter, R.anim.quick_exit)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.quick_enter, R.anim.quick_enter)
        }
        // A second tile tap or a companion fallback launch finishes the existing session immediately
        // before installing edge-to-edge or creating a DecorView.
        DictationService.instance?.liveSession?.takeIf { it.detached }?.let {
            if (savedInstanceState == null) it.finish(intent.getLongExtra(EXTRA_PRESS_MS, -1L))
            finishNow()
            return
        }
        mode = RecorderMode.selected(Prefs.liveAlerts(this), Prefs.systemPill(this))
        if (!useCustomPill) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val animEnabled = ValueAnimator.areAnimatorsEnabled()
        activeInstance = this

        val initialProvider = Prefs.provider(this)
        val hasMicPermission =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val initialConfigured = hasMicPermission &&
            if (initialProvider == Provider.Offline) Engine.isModelInstalled(this) else Prefs.useCloud(this)

        // Restoring the task must never restart audio capture.
        if (savedInstanceState == null) {
            val pressMs = intent.getLongExtra(EXTRA_PRESS_MS, -1L)
            val pressSeq = intent.getLongExtra(EXTRA_PRESS_SEQ, -1L)
            SnapMetrics.markCreate(pressMs, createdAt)
            trace = SnapTrace.from(intent, pressMs, createdAt, DictationService.instance == null)
            if (pressSeq > 0L) lastSignalSeq = pressSeq
            if (pressMs > 0L) lastSignalMs = pressMs
            if (initialConfigured) startRecorder(fromCreate = true, hasMicPermission = hasMicPermission)
            if (exiting) return // Promotion may already have completed synchronously.
        }

        if (useSystemAlert && (waiting || promotionPending || pendingStartOnFocus)) {
            // ColorOS hides the capsule until this transparent activity finishes. Keep Compose
            // and DecorView inflation off that path, including cold service starts.
            deferredUi = { installRecorderUi(initialConfigured, initialProvider, animEnabled) }
            if (waiting) awaitNativeStart()
            return
        }
        installRecorderUi(initialConfigured, initialProvider, animEnabled)
    }

    private fun awaitNativeStart() {
        nativeStartJob?.cancel()
        nativeStartJob = lifecycleScope.launch {
            // A longer model load needs the regular preparing / cancel controls.
            val state = withTimeoutOrNull(400L) {
                Murmur.state.first {
                    (it.phase != Phase.Off && it.phase != Phase.Loading) || it.error != null
                }
            }
            if (!waiting || stopped || exiting || isFinishing || isDestroyed) return@launch
            if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                exitRecorder(immediate = true)
                return@launch
            }
            if (state?.phase == Phase.Ready) DictationService.instance?.let { beginListening(it) }
            if (!promotionPending) showRecorderControls()
        }
    }

    private fun installRecorderUi(initialConfigured: Boolean, initialProvider: Provider, animEnabled: Boolean) {
        val transparent = android.graphics.Color.TRANSPARENT
        val barStyle = SystemBarStyle.dark(transparent)
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
        window.decorView.post { SnapMetrics.markFirstFrame(SystemClock.uptimeMillis()) }
        setContent {
            val liveState by Murmur.state.collectAsState()
            // Freeze displayed card state while fading out so Cancel / Finish never flashes another state.
            val frozenState = remember { FrozenHolder(liveState) }
            val frozenBusy = remember { FrozenHolder(waiting || copying) }
            if (!exiting) {
                frozenState.value = liveState
                frozenBusy.value = waiting || copying
            }
            val state = frozenState.value
            val busy = frozenBusy.value
            val showPill = useCustomPill && (recording || waiting || exiting && state.phase.isActive)
            // The pill contains controls only. Live text opens in a separate secure dialog.
            val secure = !showPill
            DisposableEffect(secure) {
                if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                onDispose {}
            }

            val reveal = remember { Animatable(if (animEnabled) 0f else 1f) }
            val enterSlidePx = with(LocalDensity.current) { 14.dp.toPx() }
            val exitSlidePx = with(LocalDensity.current) { 10.dp.toPx() }
            LaunchedEffect(Unit) {
                if (animEnabled && !exiting) {
                    reveal.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 110, easing = FastOutSlowInEasing),
                    )
                }
            }
            LaunchedEffect(exiting) {
                if (!exiting) return@LaunchedEffect
                if (animEnabled && !stopped && !isFinishing) {
                    reveal.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 75, easing = FastOutSlowInEasing),
                    )
                }
                if (!isFinishing) {
                    // Commit a fully invisible frame before removing the task so ColorOS cannot flash the card back.
                    window.decorView.visibility = View.INVISIBLE
                    window.decorView.post { finishNow() }
                }
            }
            BackHandler { if (expanded && recording) expanded = false else exitRecorder() }
            LaunchedEffect(waiting, liveState.phase, liveState.error, exiting) {
                if (!waiting || stopped || isFinishing || exiting) return@LaunchedEffect
                when {
                    liveState.phase == Phase.Ready -> {
                        val svc = DictationService.instance
                        if (svc != null) beginListening(svc)
                        else {
                            waiting = false
                            problem = "Microphone unavailable"
                        }
                    }
                    liveState.phase.isActive || liveState.phase == Phase.Busy -> {
                        waiting = false
                        problem = "Another session is already active."
                    }
                    liveState.phase == Phase.Off && liveState.error != null -> {
                        waiting = false
                        problem = liveState.error
                    }
                    else -> {
                        delay(15000)
                        waiting = false
                        problem = "Murmur took too long to start."
                    }
                }
            }
            LaunchedEffect(liveState.phase, exiting) {
                if (!exiting && recording && !liveState.phase.isActive && !Murmur.state.value.phase.isActive) {
                    recording = false
                    copying = false
                    trace?.ended(liveState.error)
                    if (liveState.error == NO_WORDS) {
                        android.widget.Toast.makeText(this@QuickDictateActivity, NO_WORDS,
                            android.widget.Toast.LENGTH_SHORT).show()
                        exitRecorder()
                    } else problem = liveState.error ?: "Recording stopped"
                }
            }
            MurmurTheme(ThemeMode.Dark, edgeToEdge = false) {
                if (promotionPending) return@MurmurTheme
                if (showPill) {
                    QuickPill(state, busy, expanded, toggle = { expanded = !expanded },
                        finish = ::finishRecording, cancel = { exitRecorder() },
                        modifier = Modifier.graphicsLayer { alpha = reveal.value })
                    return@MurmurTheme
                }
                // Exclude IME insets so Gboard showing/hiding behind this overlay never bounces the card.
                // Draw the Bottom scrim in GPU draw phase instead of 22 WMS setDimAmount Binder IPCs.
                Box(
                    Modifier
                        .fillMaxSize()
                        .drawBehind {
                            if (mode == RecorderMode.Bottom) {
                                val alpha = DIM_AMOUNT * reveal.value
                                if (alpha > 0f) drawRect(Color.Black.copy(alpha = alpha))
                            }
                        }
                        .systemBarsPadding()
                        .displayCutoutPadding()
                        .padding(16.dp),
                    contentAlignment = if (useCustomPill) Alignment.TopCenter else Alignment.BottomCenter,
                ) {
                    Column(
                        Modifier
                            .widthIn(max = 480.dp)
                            .graphicsLayer {
                                val p = reveal.value
                                alpha = p
                                val direction = if (useCustomPill) -1f else 1f
                                translationY = direction * (1f - p) * if (exiting) exitSlidePx else enterSlidePx
                            }
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        when {
                            !initialConfigured -> Panel {
                                Text("Set up Quick Dictate", style = MaterialTheme.typography.titleLarge)
                                Caption("Choose a provider and allow microphone access in Murmur first.")
                                Button(onClick = {
                                    startActivity(Intent(this@QuickDictateActivity, MainActivity::class.java))
                                    exitRecorder(immediate = true)
                                }) { Text("Open Murmur") }
                                TextButton(onClick = { exitRecorder() }) { Text("Cancel") }
                            }
                            result != null -> Panel {
                                Text(result.orEmpty())
                                Button(onClick = { copyAndReturn(result.orEmpty()) }) { Text("Copy and return") }
                                TextButton(onClick = { exitRecorder() }) { Text("Close") }
                            }
                            !exiting && !recording && state.phase.isActive -> Panel {
                                Text("Another session is already active.")
                                TextButton(onClick = { exitRecorder() }) { Text("Close") }
                            }
                            else -> {
                                problem?.let { Panel { Text(it, color = Color.White) } }
                                Recorder(state, initialProvider, true, busy, quick = true,
                                    cancel = { exitRecorder() }) {
                                    if (!exiting) {
                                        if (recording) finishRecording() else startRecorder()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        stopped = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action != "com.murmur.app.beta.SNAP") return
        SnapMetrics.markNewIntent()
        val pressMs = intent.getLongExtra(EXTRA_PRESS_MS, -1L)
        val pressSeq = intent.getLongExtra(EXTRA_PRESS_SEQ, -1L)
        handleSnapSignal(pressMs, pressSeq)
    }

    /** Handles a Snap Key press delivered via SnapBridge or onNewIntent while this screen is active. */
    internal fun handleSnapSignal(eventMs: Long, seq: Long): String {
        if (exiting || isFinishing || isDestroyed || stopped ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return "ignored"
        if (seq > 0L && seq == lastSignalSeq) return "duplicate"
        if (eventMs > 0L && lastSignalMs > 0L && abs(eventMs - lastSignalMs) < 350L) return "duplicate"
        if (seq > 0L) lastSignalSeq = seq
        if (eventMs > 0L) lastSignalMs = eventMs
        return when {
            recording && copying -> "already_finishing"
            recording -> {
                trace?.finish(eventMs, SystemClock.uptimeMillis())
                finishRecording()
                if (copying) "finishing" else "ignored"
            }
            waiting || pendingStartOnFocus -> {
                // A second press before mic startup finishes means stop. Don't leave a
                // deferred recorder that could begin capturing after the user has left.
                trace?.finish(eventMs, SystemClock.uptimeMillis())
                trace?.ended(null, cancelled = true)
                exitRecorder(immediate = true)
                "finishing"
            }
            result != null -> {
                copying = true
                if (hasWindowFocus()) copyAndReturn(result.orEmpty())
                "copied"
            }
            else -> {
                startRecorder(fromCreate = false)
                "restarted"
            }
        }
    }

    private fun beginListening(svc: DictationService) {
        waiting = false
        expanded = false
        if (useSystemAlert && Build.VERSION.SDK_INT >= 36) {
            SnapMetrics.markReady(SystemClock.uptimeMillis())
            val session = QuickLiveSession(svc, this, trace)
            val token = svc.listenWithToken(quick = true, trace = trace, onText = session::deliver)
            recording = token != 0L
            if (recording) {
                session.bindServiceSession(token)
                promotionPending = true
                svc.liveSession = session
                session.begin()
            }
        } else recording = svc.listen(quick = true, trace = trace, onText = ::receiveText)
        if (!recording) {
            problem = "Microphone unavailable"
            showRecorderControls()
        }
    }

    internal fun showRecorderControls() {
        promotionPending = false
        val render = deferredUi ?: return
        deferredUi = null
        if (!stopped && !exiting && !isFinishing && !isDestroyed) render()
    }

    internal fun receiveText(text: String) {
        if (!recording || isFinishing || exiting) return
        recording = false
        trace?.ended(null)
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (copying && canCopyAttached(exiting, isFinishing, hasWindowFocus(), locked, text)) {
            if (runCatching { copyText(this, text) }.isSuccess) {
                trace?.let { it.copied = it.sinceStop() }
                exitRecorder()
            } else {
                result = text
            }
        } else result = text
    }

    /** Only a confirmed system Live Update can keep recording after this activity closes. */
    internal fun releaseToAlert(): Boolean {
        if (expanded || copying || !recording || stopped || exiting || isFinishing || isDestroyed ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return false
        recording = false
        exiting = true
        deferredUi = null
        trace = null // QuickLiveSession owns the sample after a successful handoff.
        if (activeInstance === this) activeInstance = null
        finishNow()
        return true
    }

    internal fun finishRecording() {
        if (exiting || !recording || copying || Murmur.state.value.phase != Phase.Listening) return
        copying = true
        trace?.finish(-1L, SystemClock.uptimeMillis())
        DictationService.instance?.finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (focused && !exiting && !isFinishing && SnapKey.handle(this, event, ::finishRecording)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
        if (hasFocus && !exiting) {
            if (pendingStartOnFocus) {
                pendingStartOnFocus = false
                startRecorder(fromCreate = false)
                when (resolveDeferredStartOutcome(
                    hasDeferredUi = deferredUi != null,
                    waiting = waiting,
                    promotionPending = promotionPending,
                    keyguardLocked = getSystemService(KeyguardManager::class.java).isKeyguardLocked,
                )) {
                    DeferredStartOutcome.WaitNative -> awaitNativeStart()
                    DeferredStartOutcome.ShowFallback -> showRecorderControls()
                    DeferredStartOutcome.ExitLocked -> exitRecorder(immediate = true)
                    DeferredStartOutcome.KeepPending -> Unit
                }
            } else if (copying && result != null) {
                copyAndReturn(result.orEmpty())
            }
        }
    }

    private fun startRecorder(fromCreate: Boolean = false, hasMicPermission: Boolean? = null) {
        if (exiting || isFinishing || isDestroyed || stopped ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        val micGranted = hasMicPermission
            ?: (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        if (!micGranted) return
        if (!fromCreate && !focused) return
        if (recording || waiting) return
        // onCreate just verified the provider, including the offline model files.
        if (!fromCreate) {
            val ready = if (Prefs.provider(this) == Provider.Offline) Engine.isModelInstalled(this) else Prefs.useCloud(this)
            if (!ready) return
        }
        val phase = Murmur.state.value.phase
        if (phase.isActive || phase == Phase.Busy) return
        problem = null
        copying = false
        pendingStartOnFocus = false
        Murmur.update { it.copy(error = null) }
        val svc = DictationService.instance
        if (svc != null && phase == Phase.Ready) {
            beginListening(svc)
            return
        }
        waiting = true
        runCatching { DictationService.start(this) }.onFailure {
            waiting = false
            if (fromCreate) pendingStartOnFocus = true
            else {
                problem = "Open Murmur and enable the microphone."
                showRecorderControls()
            }
        }
    }

    private fun copyAndReturn(text: String) {
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!canCopyAttached(exiting, isFinishing, hasWindowFocus(), locked, text)) return
        if (runCatching { copyText(this, text) }.isSuccess) {
            trace?.let { it.copied = it.sinceStop() }
        }
        exitRecorder()
    }

    internal fun exitRecorder(immediate: Boolean = false) {
        if (exiting) {
            if (immediate && !isFinishing) finishNow()
            return
        }
        exiting = true
        nativeStartJob?.cancel()
        nativeStartJob = null
        val noUi = deferredUi != null
        deferredUi = null
        waiting = false
        pendingStartOnFocus = false
        if (activeInstance === this) activeInstance = null
        if (recording) trace?.ended(null, cancelled = true)
        if (recording) DictationService.instance?.let { service ->
            service.liveSession?.close()
            service.cancel()
        }
        recording = false
        if (immediate || noUi) finishNow()
    }

    private fun finishNow() {
        if (isFinishing) return
        if (window.attributes.dimAmount != 0f) window.setDimAmount(0f)
        window.peekDecorView()?.visibility = View.INVISIBLE
        finishAndRemoveTask()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.quick_enter, R.anim.quick_exit)
        }
    }

    override fun onStop() {
        stopped = true
        if (!isFinishing) exitRecorder(immediate = true)
        super.onStop()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        trace?.takeIf { it.ready >= 0L || it.outcome == SnapTrace.CANCELLED }?.persist(applicationContext)
        super.onDestroy()
    }
}
