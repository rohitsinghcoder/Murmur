package com.murmur.app

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Transient recorder launched by the tile, an in-app button or the signed companion. */
class QuickDictateActivity : ComponentActivity() {
    private var firstFocus = true
    private var waiting by mutableStateOf(false)
    private var recording by mutableStateOf(false)
    private var copying by mutableStateOf(false)
    private var result by mutableStateOf<String?>(null)
    private var problem by mutableStateOf<String?>(null)
    private var focused by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Restoring the task must never restart audio capture.
        firstFocus = savedInstanceState == null
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            val state by Murmur.state.collectAsState()
            val provider = remember { Prefs.provider(this) }
            val configured = remember {
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    if (provider == Provider.Offline) Engine.isModelInstalled(this) else Prefs.useCloud(this)
            }
            BackHandler { exitRecorder() }
            LaunchedEffect(waiting, focused, state.phase, state.error) {
                if (!waiting || !focused) return@LaunchedEffect
                when {
                    state.phase == Phase.Ready -> {
                        waiting = false
                        recording = DictationService.instance?.listen { text ->
                            if (recording && !isFinishing) {
                                recording = false
                                result = text
                                if (copying && focused) copyAndReturn(text)
                            }
                        } == true
                        if (!recording) problem = "Microphone unavailable"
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
            MurmurTheme(ThemeMode.Dark) {
                Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                    Column(Modifier.widthIn(max = 480.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        when {
                            !configured -> Panel {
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
                                Recorder(state, provider, true, waiting || copying, quick = true,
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action != "com.murmur.app.beta.SNAP" || isFinishing ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        if (recording) finishRecording()
        else if (focused && result != null) copyAndReturn(result.orEmpty())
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
        if (hasFocus && firstFocus) {
            firstFocus = false
            startRecorder()
        }
    }

    private fun startRecorder() {
        if (!focused || isFinishing || getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val ready = if (Prefs.provider(this) == Provider.Offline) Engine.isModelInstalled(this) else Prefs.useCloud(this)
        if (!ready || Murmur.state.value.phase.isActive) return
        problem = null
        copying = false
        Murmur.update { it.copy(error = null) }
        waiting = true
        runCatching { DictationService.start(this) }.onFailure {
            waiting = false
            problem = "Open Murmur and enable the microphone."
        }
    }

    private fun copyAndReturn(text: String) {
        if (text.isBlank() || !hasWindowFocus() || isFinishing) return
        copyText(this, text)
        exitRecorder()
    }

    private fun exitRecorder() {
        waiting = false
        if (recording) DictationService.instance?.cancel()
        recording = false
        finishAndRemoveTask()
    }

    override fun onStop() {
        if (!isFinishing) exitRecorder()
        super.onStop()
    }
}
