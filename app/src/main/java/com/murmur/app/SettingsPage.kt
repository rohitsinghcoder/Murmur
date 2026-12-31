package com.murmur.app

import android.content.Intent
import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.widget.Toast
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*

private val GOOGLE_STYLES = listOf(CleanupStyle.Smart, CleanupStyle.Exact)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choices(values: List<T>, selected: T, name: (T) -> String, change: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.forEach { value ->
            FilterChip(selected == value, { change(value) }, { Text(name(value)) })
        }
    }
}

@Composable
internal fun SettingsPage(
    theme: ThemeMode,
    onTheme: (ThemeMode) -> Unit,
    keyboard: Boolean,
    resume: Int,
    previewPill: () -> Unit,
    back: () -> Unit,
    openPermissions: () -> Unit,
) {
    val ctx = LocalContext.current
    var provider by remember { mutableStateOf(Prefs.provider(ctx)) }
    var language by remember { mutableStateOf(Prefs.language(ctx)) }
    var style by remember { mutableStateOf(Prefs.cleanupStyle(ctx)) }
    var model by remember { mutableStateOf(Prefs.cloudModel(ctx)) }
    var adapt by remember { mutableStateOf(Prefs.autoAdaptTone(ctx)) }
    var npu by remember { mutableStateOf(Prefs.useNpu(ctx)) }
    var saveKeyboard by remember { mutableStateOf(Prefs.saveKeyboard(ctx)) }
    var stayOpen by remember { mutableStateOf(Prefs.stayOpen(ctx)) }
    var burstNpu by remember { mutableStateOf(Prefs.burstNpu(ctx)) }
    var micHaptics by remember { mutableStateOf(Prefs.micHaptics(ctx)) }
    var keyDialog by remember { mutableStateOf(false) }
    val keyRev by Prefs.keyRevision.collectAsState()
    var hasKey by remember(provider, keyRev) {
        mutableStateOf(Prefs.keyStatus(ctx, provider) == KeyStatus.Valid)
    }
    LaunchedEffect(provider, resume) {
        if (provider != Provider.Offline) {
            val st = Prefs.keyStatus(ctx, provider)
            if (st == KeyStatus.Unknown || st == KeyStatus.Failed) {
                withContext(Dispatchers.IO) { Prefs.apiKey(ctx, provider) }
            }
        }
    }
    val status by ModelInstaller.status.collectAsState()
    val cpuInstalled = remember(status) { Engine.isCpuInstalled(ctx) }
    val npuInstalled = remember(status) { Engine.isNpuInstalled(ctx) }
    val canDownloadNpu = remember { Engine.canDownloadNpu(ctx) }
    val modelPacks = remember(canDownloadNpu, npuInstalled, cpuInstalled) {
        ModelPack.entries
            .filter { it != ModelPack.Npu || canDownloadNpu }
            .map { it to if (it == ModelPack.Npu) npuInstalled else cpuInstalled }
    }
    val snapHelper = remember(resume) {
        val intent = ctx.packageManager.getLaunchIntentForPackage("com.murmur.snap")
        @Suppress("DEPRECATION")
        if (intent != null && ctx.packageManager.checkSignatures(ctx.packageName, "com.murmur.snap") ==
            android.content.pm.PackageManager.SIGNATURE_MATCH) intent else null
    }

    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Panel {
                    Text("Transcription", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Choices(Provider.entries, provider, { it.label }) {
                        provider = it
                        Prefs.setProvider(ctx, it)
                        DictationService.instance?.syncEngineWithPrefs()
                    }
                    Caption(when (provider) {
                        Provider.Gemini -> "Gemini Transcribe 1 processes your recording when you finish. If unavailable, Murmur falls back to Groq (if saved) and then Offline."
                        Provider.Live -> "Gemini Live streams as you speak, so there is less to send after you stop. Cancelling cannot recall audio already sent. Fallback order: Gemini → Groq (if saved) → Offline."
                        Provider.Groq -> "Groq Whisper transcribes speech and can polish the result."
                        Provider.Offline -> "Uses only a downloaded model. Audio stays on your phone."
                    })
                    if (provider != Provider.Offline) {
                        FilledTonalButton(onClick = { keyDialog = true }) {
                            val brand = if (provider.google) "Google AI Studio" else "Groq"
                            Text(if (hasKey) "Manage $brand key" else "Add $brand key")
                        }
                        Caption("Sends audio, dictionary terms and any text you explicitly ask to edit to " +
                            (if (provider.google) "Google. Free tier data may be used to improve Google products."
                            else "Groq. Tone matching also sends the app name."))
                        if (provider == Provider.Groq) {
                            Choices(CloudModel.entries, model, { it.label }) { model = it; Prefs.setCloudModel(ctx, it) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Match tone to app", Modifier.weight(1f))
                                Switch(adapt, { adapt = it; Prefs.setAutoAdaptTone(ctx, it) })
                            }
                        }
                        Text("Writing style", fontWeight = FontWeight.SemiBold)
                        val styles = if (provider.google) GOOGLE_STYLES else CleanupStyle.entries
                        Choices(styles, if (style in styles) style else CleanupStyle.Smart, { it.label }) {
                            style = it
                            Prefs.setCleanupStyle(ctx, it)
                        }
                        Caption(if (style == CleanupStyle.Exact) "Keep your wording and apply dictionary corrections."
                            else "Clean up fillers and self-corrections while keeping your tone.")
                    }
                    Text("Spoken language", fontWeight = FontWeight.SemiBold)
                    Choices(Language.entries, language, { it.label }) { language = it; Prefs.setLanguage(ctx, it) }
                    if (language == Language.Hinglish) {
                        Caption("Hinglish uses Hindi recognition and writes Hindi in Roman letters. Check names and spellings.")
                    }
                    if (language.requiresMultilingual && (!npuInstalled || (!npu && cpuInstalled))) {
                        Caption("The English CPU model can’t recognize ${language.label}. Offline recordings are kept for retry when possible.")
                    }
                }
            }
            item {
                Panel {
                    Text("Appearance", fontWeight = FontWeight.SemiBold)
                    Choices(ThemeMode.entries, theme, { it.label }, onTheme)
                    HorizontalDivider()
                    LiveAlertSetting(resume, previewPill)
                }
            }
            item {
                Panel {
                    Text("Snap Key", fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Quick Dictate haptics", fontWeight = FontWeight.Medium)
                            Caption("Feel a tap when the mic starts and stops. Follows system touch feedback.")
                        }
                        Switch(micHaptics, { enabled ->
                            micHaptics = enabled
                            Prefs.setMicHaptics(ctx, enabled)
                        })
                    }
                    HorizontalDivider()
                    if (snapHelper != null) {
                        Caption("Use Murmur Key to start dictation from other apps. Press again to finish and copy, then paste with Gboard.")
                        FilledTonalButton(onClick = { ctx.startActivity(snapHelper) }) { Text("Open Murmur Key") }
                    } else {
                        Caption("Check whether your phone sends side button presses to Murmur.")
                        FilledTonalButton(onClick = {
                            ctx.startActivity(Intent(ctx, SnapKeyActivity::class.java))
                        }) { Text("Test Snap Key") }
                    }
                }
            }
            item {
                Panel {
                    Text("Dictate in other apps", fontWeight = FontWeight.SemiBold)
                    Caption("Keep Gboard selected. Tap Quick Dictate in Quick Settings to start recording, then Finish & copy. Paste in your app.")
                    if (Build.VERSION.SDK_INT >= 33) {
                        FilledTonalButton(onClick = {
                            ctx.getSystemService(StatusBarManager::class.java).requestAddTileService(
                                ComponentName(ctx, MurmurTileService::class.java), "Quick Dictate",
                                Icon.createWithResource(ctx, R.drawable.ic_mic), ctx.mainExecutor,
                            ) { result ->
                                val message = when (result) {
                                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Quick Dictate added"
                                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Quick Dictate is already in Quick Settings"
                                    else -> "You can also add Quick Dictate from Quick Settings → Edit"
                                }
                                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                            }
                        }) { Text("Add Quick Dictate tile") }
                    } else Caption("Add Quick Dictate from Quick Settings → Edit.")
                    HorizontalDivider()
                    Text("Murmur Voice", fontWeight = FontWeight.SemiBold)
                    Caption("Tap Dictate or hold until the mic starts and release to finish. Slide left off the button to cancel a hold.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Keep voice keyboard open", Modifier.weight(1f))
                        Switch(stayOpen, { stayOpen = it; Prefs.setStayOpen(ctx, it) })
                    }
                    Caption(if (stayOpen) "Dictate again, undo, or tap Select last and then Edit to revise by voice."
                        else "Return to your previous keyboard after each dictation.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Save keyboard history and retries", Modifier.weight(1f))
                        Switch(saveKeyboard, { saveKeyboard = it; Prefs.setSaveKeyboard(ctx, it) })
                    }
                    if (!saveKeyboard) Caption("Keyboard results and failed recordings won’t be saved. Cloud processing, Quick Dictate and existing history are unchanged.")
                    Caption("Tap language or style on the keyboard to cycle settings for that app. ↳ follows the main language. Chat drops the final period in short messages.")
                    TextButton(onClick = {
                        Prefs.clearProfiles(ctx)
                        Toast.makeText(ctx, "Per-app settings reset", Toast.LENGTH_SHORT).show()
                    }) { Text("Reset per-app settings") }
                    TextButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }) {
                        Text(if (keyboard) "Manage keyboards" else "Enable Murmur Voice")
                    }
                }
            }
            item {
                OfflineModelsPanel(
                    state = OfflineModelsUiState(
                        packs = modelPacks,
                        status = status,
                        showNpuToggle = npuInstalled && cpuInstalled,
                        preferNpu = npu,
                    ),
                    onDownload = { pack -> ModelInstaller.start(ctx.applicationContext, pack) },
                    onCancel = ModelInstaller::cancel,
                    onPreferNpu = {
                        npu = it
                        Prefs.setUseNpu(ctx, it)
                        DictationService.instance?.reloadModel()
                    },
                )
            }
            item {
                Panel {
                    if (npuInstalled) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("NPU performance mode", Modifier.weight(1f))
                            Switch(burstNpu, {
                                burstNpu = it
                                Prefs.setBurstNpu(ctx, it)
                                DictationService.instance?.reloadModel()
                            })
                        }
                        Caption("May use more battery. Murmur releases the model after 90 seconds of inactivity.")
                        HorizontalDivider()
                    }
                    Text("Local data & permissions", fontWeight = FontWeight.SemiBold)
                    Caption("History is stored locally. Cloud providers receive dictionary hints. Up to five failed recordings are cached for manual retry. New clips are encrypted. The oldest is replaced when full.")
                    Caption("Snap Key timings and outcomes stay on this device for 90 days. These diagnostics contain no audio or text.")
                    TimingReport()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = openPermissions) { Text("Setup & permissions") }
                        TextButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", ctx.packageName, null))) }) { Text("App info") }
                    }
                }
            }
        }
    }
    if (keyDialog) KeyDialog(provider, hasKey, { keyDialog = false }) {
        hasKey = it
        keyDialog = false
        DictationService.instance?.syncEngineWithPrefs()
    }
}

@Composable
private fun TimingReport() {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "Hide timing report" else "View timing report")
    }
    if (!expanded) return
    val app = LocalContext.current.applicationContext
    var days by remember { mutableIntStateOf(7) }
    Choices(listOf(7, 30, SnapArchive.DAYS), days, { "$it days" }) { days = it }
    val report by produceState("Reading timings…", days) {
        val window = days
        value = withContext(Dispatchers.IO) {
            runCatching { SnapArchive.open(app).report(window) }.getOrDefault("Couldn’t read timings.")
        }
    }
    SelectionContainer { Text(report, style = MaterialTheme.typography.bodyMedium) }
}

internal data class OfflineModelsUiState(
    val packs: List<Pair<ModelPack, Boolean>>,
    val status: ModelInstaller.Status = ModelInstaller.Status(),
    val showNpuToggle: Boolean = false,
    val preferNpu: Boolean = true,
)

@Composable
internal fun OfflineModelsPanel(
    state: OfflineModelsUiState,
    onDownload: (ModelPack) -> Unit,
    onCancel: () -> Unit,
    onPreferNpu: (Boolean) -> Unit,
) {
    Panel {
        Text("Offline models", fontWeight = FontWeight.SemiBold)
        Caption("Optional fallback for cloud dictation. Keep Murmur open until the download finishes.")
        for ((pack, installed) in state.packs) {
            if (installed) Caption(pack.label + "  ·  Installed")
            else OutlinedButton(
                onClick = { onDownload(pack) },
                enabled = !state.status.running,
            ) { Text("Download " + pack.label) }
        }
        if (state.status.message.isNotBlank()) Caption(state.status.message)
        if (state.status.running) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
        if (state.showNpuToggle) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Prefer Snapdragon NPU", Modifier.weight(1f))
            Switch(state.preferNpu, onPreferNpu)
        }
    }
}

@Composable
internal fun OfflineSettingsView(
    language: Language,
    offlineModels: OfflineModelsUiState,
    back: () -> Unit = {},
    onProvider: (Provider) -> Unit = {},
    onLanguage: (Language) -> Unit = {},
    onDownload: (ModelPack) -> Unit = {},
    onCancel: () -> Unit = {},
    onPreferNpu: (Boolean) -> Unit = {},
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Panel {
                    Text("Transcription", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Choices(Provider.entries, Provider.Offline, { it.label }, onProvider)
                    Caption("Uses only a downloaded model. Audio stays on your phone.")
                    Text("Spoken language", fontWeight = FontWeight.SemiBold)
                    Choices(Language.entries, language, { it.label }, onLanguage)
                }
            }
            item {
                OfflineModelsPanel(
                    state = offlineModels,
                    onDownload = onDownload,
                    onCancel = onCancel,
                    onPreferNpu = onPreferNpu,
                )
            }
        }
    }
}

@Composable
private fun KeyDialog(provider: Provider, exists: Boolean, close: () -> Unit, saved: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun save(value: String) {
        busy = true
        scope.launch {
            error = withContext(Dispatchers.IO) {
                try {
                    if (value.isNotBlank()) {
                        if (provider.google) Gemini.test(value, provider == Provider.Live)
                        else GroqClient.testConnection(value).getOrThrow()
                    }
                    if (Prefs.setApiKey(ctx, provider, value)) "" else "Unable to save securely on this device."
                } catch (e: Gemini.Failure) {
                    e.message.orEmpty()
                } catch (_: Exception) {
                    "Check your key, model access and internet connection."
                }
            }
            busy = false
            if (error.isBlank()) saved(value.isNotBlank())
        }
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) close() },
        title = { Text(if (provider.google) "Google AI Studio" else "Groq") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption(if (exists) "Key saved securely on this phone. Enter a replacement below." else
                    "Your key is encrypted on this device. Testing checks model access without sending audio.")
                OutlinedTextField(key, { key = it }, singleLine = true, enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(), label = { Text("API key") })
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                if (exists) TextButton(onClick = { save("") }, enabled = !busy) { Text("Remove key") }
                else TextButton(onClick = {
                    val url = if (provider.google) "https://aistudio.google.com/apikey" else "https://console.groq.com/keys"
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
                }) { Text("Get an API key") }
            }
        },
        confirmButton = {
            Button(onClick = { save(key.trim()) }, enabled = !busy && key.isNotBlank()) {
                Text(if (busy) "Checking…" else "Test and save")
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("Cancel") } },
    )
}
