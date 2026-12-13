package com.murmur.app

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Reproducible, privacy-safe Compose preview fixtures using fictional data only.
 * Debug source set only; excluded from release APKs.
 */
private object FictionalQaData {
    val timeFormat = SimpleDateFormat("h:mm a", Locale.US)
    val recent = listOf(
        Dictation(
            id = 1L,
            text = "Pick up basil, olive oil, and sourdough bread on the way home.",
            at = 1_765_600_200_000L,
            audioMs = 4_200L,
            app = "Notes",
            source = "Offline",
        ),
        Dictation(
            id = 2L,
            text = "Move the Thursday architecture sync to 10:30 AM.",
            at = 1_765_596_600_000L,
            audioMs = 3_100L,
            app = "Notes",
            source = "Gemini",
        ),
        Dictation(
            id = 3L,
            text = "Check airplane mode fallback and retry discard before tagging.",
            at = 1_765_593_000_000L,
            audioMs = 3_800L,
            app = null,
            source = "Offline",
        ),
    )
}

@Preview(name = "1a. Home (Light)", showSystemUi = true, device = "spec:width=412dp,height=915dp,dpi=420")
@Composable
internal fun HomeLightPreview() {
    MurmurTheme(ThemeMode.Light, edgeToEdge = false) {
        Surface(Modifier.fillMaxSize()) {
            HomeContent(
                state = DictationState(phase = Phase.Ready, lastSource = "Offline · CPU"),
                provider = Provider.Offline,
                language = Language.English.label,
                configured = true,
                keyboard = true,
                waiting = false,
                retrying = false,
                loaded = true,
                history = FictionalQaData.recent,
                timeFormat = FictionalQaData.timeFormat,
            )
        }
    }
}

@Preview(
    name = "1b. Home (Dark)",
    showSystemUi = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    device = "spec:width=412dp,height=915dp,dpi=420",
)
@Composable
internal fun HomeDarkPreview() {
    MurmurTheme(ThemeMode.Dark, edgeToEdge = false) {
        Surface(Modifier.fillMaxSize()) {
            HomeContent(
                state = DictationState(phase = Phase.Ready, lastSource = "Offline · CPU"),
                provider = Provider.Offline,
                language = Language.English.label,
                configured = true,
                keyboard = true,
                waiting = false,
                retrying = false,
                loaded = true,
                history = FictionalQaData.recent,
                timeFormat = FictionalQaData.timeFormat,
            )
        }
    }
}

@Preview(name = "2a. Offline Settings (CPU Installed)", showSystemUi = true, device = "spec:width=412dp,height=915dp,dpi=420")
@Composable
internal fun OfflineSettingsInstalledPreview() {
    MurmurTheme(ThemeMode.Light, edgeToEdge = false) {
        Surface(Modifier.fillMaxSize()) {
            OfflineSettingsView(
                language = Language.English,
                offlineModels = OfflineModelsUiState(
                    packs = listOf(ModelPack.Cpu to true),
                    status = ModelInstaller.Status(),
                    showNpuToggle = false,
                    preferNpu = false,
                ),
            )
        }
    }
}

@Preview(name = "2b. Offline Settings (Downloading)", showSystemUi = true, device = "spec:width=412dp,height=915dp,dpi=420")
@Composable
internal fun OfflineSettingsDownloadingPreview() {
    MurmurTheme(ThemeMode.Light, edgeToEdge = false) {
        Surface(Modifier.fillMaxSize()) {
            OfflineSettingsView(
                language = Language.English,
                offlineModels = OfflineModelsUiState(
                    packs = listOf(ModelPack.Cpu to false),
                    status = ModelInstaller.Status(running = true, message = "Downloaded 214 MB"),
                    showNpuToggle = false,
                    preferNpu = false,
                ),
            )
        }
    }
}

@Preview(name = "3a. Voice Keyboard in Dummy Note (Light)", showSystemUi = true, device = "spec:width=412dp,height=915dp,dpi=420")
@Composable
internal fun KeyboardInDummyNoteLightPreview() {
    KeyboardInDummyNoteFixture(themeMode = ThemeMode.Light, dark = false, privateField = false)
}

@Preview(
    name = "3b. Voice Keyboard in Dummy Note (Dark)",
    showSystemUi = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    device = "spec:width=412dp,height=915dp,dpi=420",
)
@Composable
internal fun KeyboardInDummyNoteDarkPreview() {
    KeyboardInDummyNoteFixture(themeMode = ThemeMode.Dark, dark = true, privateField = false)
}

@Preview(name = "3c. Voice Keyboard Blocked Password Field", showSystemUi = true, device = "spec:width=412dp,height=915dp,dpi=420")
@Composable
internal fun KeyboardPasswordBlockedPreview() {
    KeyboardInDummyNoteFixture(themeMode = ThemeMode.Light, dark = false, privateField = true)
}

@Composable
private fun KeyboardInDummyNoteFixture(
    themeMode: ThemeMode,
    dark: Boolean,
    privateField: Boolean,
) {
    MurmurTheme(themeMode, edgeToEdge = false) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        if (privateField) "Sample Sign-In (Fictional)" else "Sample Note (Fictional)",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Panel {
                        if (privateField) {
                            Text("Password", style = MaterialTheme.typography.labelLarge)
                            Text("••••••••••••", style = MaterialTheme.typography.bodyLarge)
                            Caption("Protected password field — Murmur Voice disables dictation.")
                        } else {
                            Text(
                                "Weekend grocery list:\n- Sourdough bread\n- Cherry tomatoes\n- Fresh basil",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
                HorizontalDivider()
                val statusText = remember(privateField) {
                    if (privateField) "Private field · switch keyboards" else "Murmur Voice  ·  Offline"
                }
                val buttonText = remember(privateField) {
                    if (privateField) "Unavailable" else "Dictate"
                }
                AndroidView(
                    modifier = Modifier.fillMaxWidth(),
                    factory = { ctx ->
                        val views = buildKeyboardPanel(
                            ctx = ctx,
                            themeMode = themeMode,
                            dark = dark,
                            landscape = false,
                            onMic = {},
                            onSecondary = {},
                            onKeyboard = {},
                            onApp = {},
                        )
                        views.status.text = statusText
                        views.mic.text = buttonText
                        views.mic.isEnabled = !privateField
                        views.mic.alpha = if (privateField) 0.58f else 1f
                        views.meter.update(active = false, sample = 0f)
                        views.root
                    },
                )
            }
        }
    }
}
