package com.murmur.app

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** This screen observes only key events delivered to its own active window. */
class SnapKeyActivity : ComponentActivity() {
    private var trial by mutableStateOf(KeyTrial())
    private var deadline by mutableLongStateOf(0L)
    private var expired by mutableStateOf(false)
    private var observed by mutableStateOf<String?>(null)
    private var enabled by mutableStateOf<SideKey?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enabled = SnapKey.read(this)
        setContent {
            MurmurTheme(Prefs.theme(this)) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                            Text("Snap Key", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        }
                        TestCard()
                        Panel {
                            Text("While Murmur is open", style = MaterialTheme.typography.titleMedium)
                            Caption("If both presses register, you can enable the key. On Murmur’s home screen, press once to dictate and again to finish and copy.")
                            Caption("This test uses no microphone, system logs or Accessibility. It can only see presses sent to this screen.")
                        }
                        enabled?.let { paired -> Panel {
                            Text("In-app shortcut enabled", fontWeight = FontWeight.SemiBold)
                            Caption(paired.description)
                            OutlinedButton(onClick = { save(null) }) { Text("Remove shortcut") }
                        } }
                    }
                }
            }
        }
    }

    @Composable
    private fun TestCard() {
        var remaining by remember(deadline) { mutableIntStateOf(SECONDS) }
        val testing = deadline != 0L
        LaunchedEffect(deadline) {
            val end = deadline
            if (end == 0L) return@LaunchedEffect
            while (deadline == end) {
                val ms = end - SystemClock.elapsedRealtime()
                if (ms <= 0) {
                    deadline = 0L
                    expired = true
                    break
                }
                remaining = ((ms + 999) / 1000).toInt()
                delay(minOf(250L, ms))
            }
        }

        val heading = when {
            trial.confirmed -> "Both presses detected"
            testing && trial.presses == 1 -> "Press once more"
            testing -> "Press the Snap Key"
            expired && trial.presses == 1 -> "One press detected"
            expired && observed != null -> "No matching side key"
            expired -> "No signal received"
            else -> "Test your side button"
        }
        Surface(shape = RoundedCornerShape(26.dp), color = MaterialTheme.colorScheme.primaryContainer) {
            Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(heading, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(when {
                    trial.confirmed -> "Android delivered two matching events. Enable the shortcut to try dictation."
                    expired -> "Try again with a longer press. If nothing registers, use the Quick Dictate tile with Gboard."
                    testing -> "Press and release twice, one second apart. If nothing registers, hold the key for two seconds and release."
                    else -> "Leave Snap Key set to No action. Start the test, then press the side button twice, one second apart."
                }, style = MaterialTheme.typography.bodyLarge)
                if (testing) {
                    LinearProgressIndicator(progress = { remaining.toFloat() / SECONDS }, Modifier.fillMaxWidth())
                    Text("$remaining s remaining", style = MaterialTheme.typography.labelLarge)
                }
                (trial.key?.description ?: observed)?.let {
                    Text(it, style = MaterialTheme.typography.labelLarge)
                }
                if (trial.confirmed && enabled != trial.key) {
                    Button(onClick = { save(trial.key) }, modifier = Modifier.fillMaxWidth()) {
                        Text("Enable in Murmur")
                    }
                }
                Button(onClick = {
                    if (testing) reset() else {
                        reset()
                        deadline = SystemClock.elapsedRealtime() + SECONDS * 1000L
                    }
                }, modifier = Modifier.fillMaxWidth()) {
                    Text(when {
                        testing -> "Cancel test"
                        trial.confirmed || expired -> "Test again"
                        else -> "Start test"
                    })
                }
            }
        }
    }

    private fun save(key: SideKey?) {
        SnapKey.save(this, key)
        enabled = key
        reset()
    }

    private fun reset() {
        deadline = 0L
        expired = false
        observed = null
        trial = KeyTrial()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (hasWindowFocus() && deadline > SystemClock.elapsedRealtime() &&
            event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val key = event.sideKey()
            if (key != null) {
                trial = trial.press(key, event.eventTime, event.repeatCount)
                if (trial.confirmed) deadline = 0L
                return true
            }
            // Show a diagnostic for unsupported hardware events without intercepting them.
            if (!event.isPrintingKey && event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0 &&
                !event.isCanceled && event.keyCode != KeyEvent.KEYCODE_BACK) {
                observed = "Other input · " + SideKey(event.keyCode, event.scanCode).description
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        if (deadline != 0L) reset()
        super.onPause()
    }

    private companion object { const val SECONDS = 15 }
}
