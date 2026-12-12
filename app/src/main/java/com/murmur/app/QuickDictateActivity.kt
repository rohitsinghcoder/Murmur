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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Transient recorder launched by the tile, an in-app button or the signed companion. */
class QuickDictateActivity : ComponentActivity() {
    companion object {
        const val EXTRA_PRESS_MS = "press_ms"
        const val EXTRA_PRESS_SEQ = "press_seq"

        @Volatile
        internal var activeInstance: QuickDictateActivity? = null
            private set
    }

    private var waiting by mutableStateOf(false)
    private var recording by mutableStateOf(false)
    private var copying by mutableStateOf(false)
    private var result by mutableStateOf<String?>(null)
    private var problem by mutableStateOf<String?>(null)
    private var focused by mutableStateOf(false)
    private var pendingStartOnFocus = false
    private var stopped = false
    private var lastSignalSeq = -1L
    private var lastSignalMs = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        val transparent = android.graphics.Color.TRANSPARENT
        val barStyle = SystemBarStyle.dark(transparent)
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        activeInstance = this

        val initialProvider = Prefs.provider(this)
        val initialConfigured =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                if (initialProvider == Provider.Offline) Engine.isModelInstalled(this) else Prefs.useCloud(this)

        // Restoring the task must never restart audio capture.
        if (savedInstanceState == null) {
            val pressMs = intent.getLongExtra(EXTRA_PRESS_MS, -1L)
            val pressSeq = intent.getLongExtra(EXTRA_PRESS_SEQ, -1L)
            SnapMetrics.markCreate(pressMs, SystemClock.uptimeMillis())
            if (pressSeq > 0L) lastSignalSeq = pressSeq
            if (pressMs > 0L) lastSignalMs = pressMs
            if (initialConfigured) startRecorder(fromCreate = true)
        }

        window.decorView.post { SnapMetrics.markFirstFrame(SystemClock.uptimeMillis()) }

        setContent {
            val state by Murmur.state.collectAsState()
            val animEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
            val reveal = remember { Animatable(if (animEnabled) 0f else 1f) }
            val slidePx = with(LocalDensity.current) { 14.dp.toPx() }
            LaunchedEffect(Unit) {
                if (animEnabled) {
                    reveal.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 110, easing = FastOutSlowInEasing),
                    )
                }
            }
            BackHandler { exitRecorder() }
            LaunchedEffect(waiting, state.phase, state.error) {
                if (!waiting || stopped || isFinishing) return@LaunchedEffect
                when {
                    state.phase == Phase.Ready -> {
                        val svc = DictationService.instance
                        if (svc != null) beginListening(svc)
                        else {
                            waiting = false
                            problem = "Microphone unavailable"
                        }
                    }
                    state.phase.isActive || state.phase == Phase.Busy -> {
                        waiting = false
                        problem = "Another session is already active."
                    }
                    state.phase == Phase.Off && state.error != null -> {
                        waiting = false
                        problem = state.error
                    }
                    else -> {
                        delay(15000)
                        waiting = false
                        problem = "Murmur took too long to start."
                    }
                }
            }
            LaunchedEffect(state.phase) {
                if (recording && !state.phase.isActive && !Murmur.state.value.phase.isActive) {
                    recording = false
                    copying = false
                    problem = state.error ?: "Recording stopped"
                }
            }
            MurmurTheme(ThemeMode.Dark, edgeToEdge = false) {
                Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                    Column(
                        Modifier
                            .widthIn(max = 480.dp)
                            .graphicsLayer {
                                val p = reveal.value
                                alpha = p
                                translationY = (1f - p) * slidePx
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
                                    exitRecorder()
                                }) { Text("Open Murmur") }
                                TextButton(onClick = ::exitRecorder) { Text("Cancel") }
                            }
                            result != null -> Panel {
                                Text(result.orEmpty())
                                Button(onClick = { copyAndReturn(result.orEmpty()) }) { Text("Copy and return") }
                                TextButton(onClick = ::exitRecorder) { Text("Close") }
                            }
                            !recording && state.phase.isActive -> Panel {
                                Text("Another session is already active.")
                                TextButton(onClick = ::exitRecorder) { Text("Close") }
                            }
                            else -> {
                                problem?.let { Panel { Text(it, color = Color.White) } }
                                Recorder(state, initialProvider, true, waiting || copying, quick = true,
                                    cancel = ::exitRecorder) {
                                    if (recording) finishRecording() else startRecorder()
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
        if (isFinishing || isDestroyed || stopped ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return "ignored"
        if (seq > 0L && seq == lastSignalSeq) return "duplicate"
        if (eventMs > 0L && lastSignalMs > 0L && abs(eventMs - lastSignalMs) < 350L) return "duplicate"
        if (seq > 0L) lastSignalSeq = seq
        if (eventMs > 0L) lastSignalMs = eventMs
        return when {
            recording && copying -> "already_finishing"
            recording -> {
                finishRecording()
                if (copying) "finishing" else "ignored"
            }
            waiting -> "starting"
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
        recording = svc.listen { text ->
            if (recording && !isFinishing) {
                recording = false
                result = text
                if (copying && hasWindowFocus()) copyAndReturn(text)
            }
        }
        if (!recording) problem = "Microphone unavailable"
    }

    private fun finishRecording() {
        if (!recording || copying || Murmur.state.value.phase != Phase.Listening) return
        copying = true
        DictationService.instance?.finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (focused && !isFinishing && SnapKey.handle(this, event, ::finishRecording)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
        if (hasFocus) {
            if (pendingStartOnFocus) {
                pendingStartOnFocus = false
                startRecorder(fromCreate = false)
            } else if (copying && result != null) {
                copyAndReturn(result.orEmpty())
            }
        }
    }

    private fun startRecorder(fromCreate: Boolean = false) {
        if (isFinishing || isDestroyed || stopped ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!fromCreate && !focused) return
        val ready = if (Prefs.provider(this) == Provider.Offline) Engine.isModelInstalled(this) else Prefs.useCloud(this)
        if (!ready || recording || waiting) return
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
            else problem = "Open Murmur and enable the microphone."
        }
    }

    private fun copyAndReturn(text: String) {
        if (text.isBlank() || !hasWindowFocus() || isFinishing) return
        copyText(this, text)
        exitRecorder()
    }

    private fun exitRecorder() {
        waiting = false
        pendingStartOnFocus = false
        if (activeInstance === this) activeInstance = null
        if (recording) DictationService.instance?.cancel()
        recording = false
        finishAndRemoveTask()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onStop() {
        stopped = true
        if (!isFinishing) exitRecorder()
        super.onStop()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }
}
