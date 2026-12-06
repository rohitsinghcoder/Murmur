package com.murmur.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val resumeTick = mutableIntStateOf(0)
    private val themeMode = mutableStateOf(ThemeMode.System)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        themeMode.value = Prefs.theme(this)
        lifecycleScope.launch(Dispatchers.IO) {
            History.load(applicationContext)
            PersonalMemory.load(applicationContext)
        }
        setContent {
            MurmurTheme(themeMode.value) {
                MurmurApp(
                    resumeTick = resumeTick.intValue,
                    theme = themeMode.value,
                    onTheme = {
                        themeMode.value = it
                        Prefs.setTheme(this, it)
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick.intValue++
        Prefs.setBubbleClosed(this, false)
    }
}

private fun bubbleEnabled(ctx: Context): Boolean {
    val enabled = Settings.Secure.getString(
        ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    val full = "${ctx.packageName}/${BubbleService::class.java.name}"
    val short = "${ctx.packageName}/.BubbleService"
    return enabled.split(':').any { it.equals(full, true) || it.equals(short, true) }
}

private fun openFirst(ctx: Context, intents: List<Intent>) {
    for (intent in intents) {
        try {
            ctx.startActivity(intent)
            return
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
    }
}

private fun DictationState.withoutLive() = copy(levels = emptyList(), partial = "")

private class SpeedTestState {
    var running by mutableStateOf(false)
    var result by mutableStateOf<SpeedResult?>(null)
    var error by mutableStateOf<String?>(null)

    fun run() {
        error = null
        running = true
        val started = DictationService.instance?.speedTest { r ->
            running = false
            r.onSuccess { result = it }.onFailure { error = it.message ?: it.toString() }
        } == true
        if (!started) running = false
    }
}

@Composable
private fun MurmurApp(resumeTick: Int, theme: ThemeMode, onTheme: (ThemeMode) -> Unit) {
    val ctx = LocalContext.current
    val state by remember { Murmur.state.map { it.withoutLive() }.distinctUntilChanged() }
        .collectAsState(Murmur.state.value.withoutLive())
    val history by History.items.collectAsState()
    val historyLoaded by History.loaded.collectAsState()
    val memory by PersonalMemory.snapshot.collectAsState()

    var appearanceOpen by remember { mutableStateOf(false) }
    var groqKeyOpen by remember { mutableStateOf(false) }
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var dictionaryOpen by rememberSaveable { mutableStateOf(false) }

    var engineMode by remember { mutableStateOf(Prefs.engineMode(ctx)) }
    var cleanupStyle by remember { mutableStateOf(Prefs.cleanupStyle(ctx)) }
    var cloudModel by remember { mutableStateOf(Prefs.cloudModel(ctx)) }
    var autoLearn by remember { mutableStateOf(Prefs.autoLearn(ctx)) }
    var prefsTick by remember { mutableIntStateOf(0) }

    val hasCloudKey = remember(resumeTick, prefsTick) { Prefs.hasCloudKey(ctx) }
    val maskedKey = remember(resumeTick, prefsTick) { maskApiKey(Prefs.groqApiKey(ctx)) }
    val cloudActive = engineMode == EngineMode.Hybrid && hasCloudKey

    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val speed = remember { SpeedTestState() }
    val timeFormat = remember(resumeTick) { android.text.format.DateFormat.getTimeFormat(ctx) }

    fun showMessage(msg: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(msg, duration = SnackbarDuration.Short)
        }
    }

    fun copy(d: Dictation) {
        copyText(ctx, d.text)
        if (Build.VERSION.SDK_INT < 33) showMessage("Copied to clipboard")
    }

    fun editAndLearn(d: Dictation, edited: String) {
        History.updateText(ctx, d.id, edited)
        val learned = PersonalMemory.learnFromEdit(ctx, d.text, edited, autoLearned = false)
        if (learned.isNotEmpty()) {
            showMessage("Learned: ${learned.joinToString(", ") { it.display }}")
        } else {
            showMessage("Updated")
        }
    }

    fun delete(d: Dictation) {
        History.delete(ctx, d.id)
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar("Dictation deleted", "Undo", duration = SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) History.restore(ctx, d)
        }
    }

    val micGranted = remember(resumeTick) {
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val modelInstalled = remember(resumeTick) { Engine.isModelInstalled(ctx) }
    val npuInstalled = remember(resumeTick) { Engine.isNpuInstalled(ctx) }
    val cpuInstalled = remember(resumeTick) { Engine.isCpuInstalled(ctx) }
    val hasSample = remember(resumeTick) { SpeedTest.sample(ctx).exists() }
    val bubbleOn = remember(resumeTick) { bubbleEnabled(ctx) }
    val batteryFree = remember(resumeTick) {
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
    }
    var micNow by remember { mutableStateOf(false) }
    var micBlocked by rememberSaveable { mutableStateOf(false) }
    var micRefusals by rememberSaveable { mutableIntStateOf(0) }
    var rationaleBefore by remember { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        micNow = result[Manifest.permission.RECORD_AUDIO] == true
        if (!micNow) {
            micRefusals++
            val rationale = (ctx as Activity).shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            if (!rationale && (rationaleBefore || micRefusals >= 2)) micBlocked = true
        }
    }
    val hasMic = micGranted || micNow
    var notificationsAsked by rememberSaveable { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { DictationService.start(ctx) }

    fun start() {
        if (Build.VERSION.SDK_INT >= 33 && !notificationsAsked &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationsAsked = true
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            DictationService.start(ctx)
        }
    }

    val subScreenOpen = historyOpen || dictionaryOpen

    Surface(
        Modifier.fillMaxSize().then(if (subScreenOpen) Modifier.clearAndSetSemantics {} else Modifier),
        color = MaterialTheme.colorScheme.surface,
    ) {
        LazyColumn(
            Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 24.dp,
                bottom = WindowInsets.navigationBars.exclude(WindowInsets.ime).asPaddingValues()
                    .calculateBottomPadding() + 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                Header(
                    cloudActive = cloudActive,
                    onHistory = { historyOpen = true },
                    onDictionary = { dictionaryOpen = true },
                    onAppearance = { appearanceOpen = true },
                )
            }

            item(key = "status") {
                val activeLabel = when {
                    cloudActive -> "Groq ${cloudModel.label}" +
                        if (cleanupStyle != CleanupStyle.Exact) " + ${cleanupStyle.label} AI" else ""
                    else -> "Offline · ${(state.backend ?: Engine.preferredBackend(ctx))?.label ?: "Local"}"
                }
                StatusCard(
                    state = state,
                    activeLabel = activeLabel,
                    cantStart = when {
                        !hasMic -> "Allow the microphone first"
                        !hasCloudKey && !modelInstalled -> "Add a Groq API key or install an offline model"
                        else -> null
                    },
                    onStart = { start() },
                    onStop = { DictationService.stop(ctx) },
                )
            }

            item(key = "engine-label") { SectionLabel("Engine & Intelligence") }
            item(key = "engine") {
                EngineCard(
                    state = state,
                    engineMode = engineMode,
                    cleanupStyle = cleanupStyle,
                    cloudModel = cloudModel,
                    hasCloudKey = hasCloudKey,
                    maskedKey = maskedKey,
                    npuInstalled = npuInstalled,
                    cpuInstalled = cpuInstalled,
                    tick = resumeTick,
                    onEngineMode = { mode ->
                        engineMode = mode
                        Prefs.setEngineMode(ctx, mode)
                        DictationService.instance?.syncEngineWithPrefs()
                    },
                    onCleanupStyle = { style ->
                        cleanupStyle = style
                        Prefs.setCleanupStyle(ctx, style)
                    },
                    onCloudModel = { model ->
                        cloudModel = model
                        Prefs.setCloudModel(ctx, model)
                    },
                    onEditKey = { groqKeyOpen = true },
                )
            }

            item(key = "dictionary") {
                DictionarySummaryCard(
                    memory = memory,
                    autoLearn = autoLearn,
                    onClick = { dictionaryOpen = true },
                )
            }

            item(key = "try-label") { SectionLabel("Try it") }
            item(key = "try") {
                TryCard(
                    state = state,
                    onLearned = { changes ->
                        showMessage("Learned: ${changes.joinToString(", ") { it.display }}")
                    },
                )
            }

            item(key = "setup-label") { SectionLabel("Setup") }
            item(key = "setup") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(Modifier.padding(vertical = 6.dp)) {
                        SetupRow(
                            "Microphone",
                            "Needed to hear you",
                            done = hasMic,
                            action = "Allow",
                        ) {
                            if (micBlocked) {
                                openFirst(
                                    ctx,
                                    listOf(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", ctx.packageName, null),
                                        )
                                    ),
                                )
                            } else {
                                rationaleBefore = (ctx as Activity)
                                    .shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                                permissions.launch(
                                    if (Build.VERSION.SDK_INT >= 33) {
                                        arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        arrayOf(Manifest.permission.RECORD_AUDIO)
                                    }
                                )
                            }
                        }
                        SetupRow(
                            "Groq Cloud AI",
                            if (hasCloudKey) "Whisper v3 + Smart AI ready · $maskedKey"
                            else "Free fast cloud STT & cleanup (console.groq.com)",
                            done = hasCloudKey,
                            action = "Add key",
                        ) { groqKeyOpen = true }
                        SetupRow(
                            "Offline fallback model",
                            if (modelInstalled) "Nemotron installed · works with zero internet"
                            else "Optional — install via scripts/install-model.sh",
                            done = modelInstalled,
                            action = null,
                        ) {}
                        SetupRow(
                            "Bubble in other apps",
                            "Accessibility lets Murmur type into any text field",
                            done = bubbleOn,
                            action = "Turn on",
                        ) {
                            val details = if (Build.VERSION.SDK_INT >= 33) {
                                Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(
                                    Intent.EXTRA_COMPONENT_NAME,
                                    ComponentName(ctx, BubbleService::class.java).flattenToString(),
                                )
                            } else null
                            openFirst(ctx, listOfNotNull(details, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                        }
                        SetupRow(
                            "Stay ready",
                            "Keeps your phone from closing Murmur in the background",
                            done = batteryFree,
                            action = "Allow",
                        ) {
                            openFirst(
                                ctx,
                                listOf(
                                    Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${ctx.packageName}"),
                                    ),
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                                ),
                            )
                        }
                    }
                }
            }

            if (history.isNotEmpty()) {
                item(key = "recent-label") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { SectionLabel("Recent") }
                        TextButton(onClick = { historyOpen = true }, modifier = Modifier.padding(top = 12.dp)) {
                            Text("See all")
                        }
                    }
                }
                items(history.take(3), key = { "recent-${it.id}" }) { d ->
                    DictationRow(
                        d = d,
                        modifier = Modifier.animateItem(),
                        timeFormat = timeFormat,
                        onCopy = { copy(d) },
                        onEdit = { edited -> editAndLearn(d, edited) },
                        onDelete = null,
                    )
                }
            }

            if (hasSample && modelInstalled) {
                item(key = "speed") { SpeedCard(speed, enabled = state.phase == Phase.Ready) }
            }
        }
    }

    AnimatedVisibility(
        historyOpen,
        enter = slideInHorizontally { it } + fadeIn(),
        exit = slideOutHorizontally { it } + fadeOut(),
    ) {
        BackHandler { historyOpen = false }
        HistoryScreen(
            items = history,
            loaded = historyLoaded,
            timeFormat = timeFormat,
            onBack = { historyOpen = false },
            onCopy = { copy(it) },
            onEdit = { d, edited -> editAndLearn(d, edited) },
            onDelete = { delete(it) },
            onClearAll = { History.clear(ctx) },
        )
    }

    AnimatedVisibility(
        dictionaryOpen,
        enter = slideInHorizontally { it } + fadeIn(),
        exit = slideOutHorizontally { it } + fadeOut(),
    ) {
        BackHandler { dictionaryOpen = false }
        DictionaryScreen(
            memory = memory,
            autoLearn = autoLearn,
            onAutoLearn = { enabled ->
                autoLearn = enabled
                Prefs.setAutoLearn(ctx, enabled)
            },
            onBack = { dictionaryOpen = false },
            onNotify = { showMessage(it) },
        )
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        SnackbarHost(snackbar, Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)))
    }

    if (appearanceOpen) {
        AppearanceDialog(theme, onPick = onTheme, onDismiss = { appearanceOpen = false })
    }

    if (groqKeyOpen) {
        GroqKeyDialog(
            initial = Prefs.groqApiKey(ctx),
            onSave = { newKey ->
                Prefs.setGroqApiKey(ctx, newKey)
                if (newKey.isNotBlank() && engineMode == EngineMode.Offline) {
                    engineMode = EngineMode.Hybrid
                    Prefs.setEngineMode(ctx, EngineMode.Hybrid)
                }
                prefsTick++
                DictationService.instance?.syncEngineWithPrefs()
                groqKeyOpen = false
                showMessage(if (newKey.isNotBlank()) "Groq API key saved" else "Groq API key cleared")
            },
            onDismiss = { groqKeyOpen = false },
        )
    }
}

private fun maskApiKey(key: String): String {
    val k = key.trim()
    if (k.length < 10) return if (k.isEmpty()) "Not set" else "••••"
    return "${k.take(6)}••••${k.takeLast(4)}"
}

@Composable
private fun Header(
    cloudActive: Boolean,
    onHistory: () -> Unit,
    onDictionary: () -> Unit,
    onAppearance: () -> Unit,
) {
    Row(Modifier.padding(start = 4.dp, bottom = 8.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Murmur", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                if (cloudActive) "Fast AI voice typing with offline fallback"
                else "Private on-device voice typing",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box(Modifier.offset(x = 8.dp, y = (-4).dp)) {
            var menuOpen by remember { mutableStateOf(false) }
            IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Rounded.Menu, contentDescription = "Menu")
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                shape = RoundedCornerShape(20.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                DropdownMenuItem(
                    text = { Text("Dictionary") },
                    leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                    onClick = { menuOpen = false; onDictionary() },
                )
                DropdownMenuItem(
                    text = { Text("History") },
                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.List, contentDescription = null) },
                    onClick = { menuOpen = false; onHistory() },
                )
                DropdownMenuItem(
                    text = { Text("Appearance") },
                    leadingIcon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                    onClick = { menuOpen = false; onAppearance() },
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp),
    )
}

@Composable
private fun StatusCard(
    state: DictationState,
    activeLabel: String,
    cantStart: String?,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val on = state.phase != Phase.Off
    val container by animateColorAsState(
        if (on && state.phase != Phase.Loading) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        label = "status",
    )
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = container,
        modifier = Modifier.fillMaxWidth().animateContentSize(),
    ) {
        Column(Modifier.padding(22.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(
                        if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_mic),
                        contentDescription = null,
                        tint = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.size(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        when (state.phase) {
                            Phase.Off -> "Murmur is off"
                            Phase.Loading -> "Loading offline model…"
                            Phase.Ready -> "Ready"
                            Phase.Busy -> "Running speed test…"
                            Phase.Listening -> "Listening…"
                            Phase.Finishing -> state.statusHint.ifBlank { "Polishing…" }
                        },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Text(
                        when (state.phase) {
                            Phase.Off -> "Start it to use the bubble in any app"
                            Phase.Loading -> "This takes a few seconds, once"
                            else -> activeLabel
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.phase == Phase.Loading) {
                Spacer(Modifier.height(18.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
            }
            state.error?.let {
                Spacer(Modifier.height(12.dp))
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val note = if (on) {
                    state.lastLatencyMs?.let { "Last: ${it} ms · ${state.lastSource.orEmpty()}" }
                        ?: state.loadMs?.let { "Loaded in ${seconds(it)}" }
                        ?: "Tap the bubble above any keyboard"
                } else cantStart
                if (note != null) {
                    Text(
                        note,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.size(8.dp))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (on) {
                    TextButton(onClick = onStop) { Text("Turn off") }
                } else {
                    Button(
                        onClick = onStart,
                        enabled = cantStart == null,
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 14.dp),
                    ) { Text("Start") }
                }
            }
        }
    }
}

@Composable
private fun EngineCard(
    state: DictationState,
    engineMode: EngineMode,
    cleanupStyle: CleanupStyle,
    cloudModel: CloudModel,
    hasCloudKey: Boolean,
    maskedKey: String,
    npuInstalled: Boolean,
    cpuInstalled: Boolean,
    tick: Int,
    onEngineMode: (EngineMode) -> Unit,
    onCleanupStyle: (CleanupStyle) -> Unit,
    onCloudModel: (CloudModel) -> Unit,
    onEditKey: () -> Unit,
) {
    val ctx = LocalContext.current
    var useNpu by remember { mutableStateOf(Prefs.useNpu(ctx)) }
    var language by remember { mutableStateOf(Prefs.language(ctx)) }
    var livePreview by remember { mutableStateOf(Prefs.liveLocalPreview(ctx)) }
    var npuFailed by remember(tick, state.backend) { mutableStateOf(Prefs.npuFailed(ctx)) }
    val canSwitch = state.phase == Phase.Off || state.phase == Phase.Ready

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp).animateContentSize()) {
            Text("Mode", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                EngineMode.entries.forEachIndexed { i, mode ->
                    SegmentedButton(
                        selected = mode == engineMode,
                        onClick = { onEngineMode(mode) },
                        enabled = canSwitch,
                        shape = SegmentedButtonDefaults.itemShape(i, EngineMode.entries.size),
                    ) { Text(mode.label, maxLines = 1) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (engineMode == EngineMode.Hybrid) {
                    if (hasCloudKey) "Groq Whisper + Smart AI when online (~0.6 s). Auto-switches to on-device Nemotron if offline."
                    else "Add a free Groq API key below to enable Cloud + AI cleanup."
                } else {
                    "100% on-device via Nemotron. Nothing leaves your phone."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            AnimatedVisibility(engineMode == EngineMode.Hybrid) {
                Column {
                    Spacer(Modifier.height(18.dp))
                    Text("AI Cleanup", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(10.dp))
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        CleanupStyle.entries.forEachIndexed { i, style ->
                            SegmentedButton(
                                selected = style == cleanupStyle,
                                onClick = { onCleanupStyle(style) },
                                shape = SegmentedButtonDefaults.itemShape(i, CleanupStyle.entries.size),
                            ) { Text(style.label, maxLines = 1) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        cleanupStyle.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(18.dp))
                    Text("Speech Model", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(10.dp))
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        CloudModel.entries.forEachIndexed { i, m ->
                            SegmentedButton(
                                selected = m == cloudModel,
                                onClick = { onCloudModel(m) },
                                shape = SegmentedButtonDefaults.itemShape(i, CloudModel.entries.size),
                            ) { Text(m.label, maxLines = 1) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (cloudModel == CloudModel.Accurate) "Highest accuracy for fast speech & accents (~0.4 s). Fails over to Turbo automatically."
                        else "Ultra-fast (~0.25 s). Fails over to Whisper v3 automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(16.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .clickable(onClick = onEditKey)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Groq API Key", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Text(
                                maskedKey,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasCloudKey) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            )
                        }
                        TextButton(onClick = onEditKey) {
                            Text(if (hasCloudKey) "Edit / Test" else "Add")
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            Text("Language", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                Language.entries.forEachIndexed { i, l ->
                    SegmentedButton(
                        selected = l == language,
                        onClick = {
                            language = l
                            Prefs.setLanguage(ctx, l)
                        },
                        shape = SegmentedButtonDefaults.itemShape(i, Language.entries.size),
                    ) { Text(l.label, maxLines = 1) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                when (language) {
                    Language.English -> "Best accuracy for English & prevents accidental non-Latin script."
                    Language.Hindi -> "For speaking Hindi."
                    Language.Auto -> "Detects language automatically when you switch."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (npuInstalled && cpuInstalled) {
                Spacer(Modifier.height(18.dp))
                Text(
                    if (engineMode == EngineMode.Hybrid) "Offline fallback runs on" else "Runs on",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(10.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    Backend.entries.forEachIndexed { i, b ->
                        SegmentedButton(
                            selected = (b == Backend.Npu) == useNpu,
                            onClick = {
                                val npu = b == Backend.Npu
                                if (npu == useNpu && !(npu && npuFailed)) return@SegmentedButton
                                useNpu = npu
                                npuFailed = false
                                Prefs.setUseNpu(ctx, npu)
                                DictationService.instance?.reloadModel()
                            },
                            enabled = canSwitch,
                            shape = SegmentedButtonDefaults.itemShape(i, Backend.entries.size),
                        ) { Text(b.label) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    if (useNpu) "Snapdragon NPU: low battery, multilingual."
                    else "CPU (English-only): sharper offline punctuation & faster decode.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (useNpu && npuFailed) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "The NPU couldn't start, so Murmur used the CPU. Tap NPU to retry.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (engineMode == EngineMode.Hybrid && (npuInstalled || cpuInstalled)) {
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Live on-device preview", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Streams draft words locally while recording, then swaps in Cloud AI on stop",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.size(12.dp))
                    Switch(
                        checked = livePreview,
                        onCheckedChange = { on ->
                            livePreview = on
                            Prefs.setLiveLocalPreview(ctx, on)
                            DictationService.instance?.syncEngineWithPrefs()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun DictionarySummaryCard(
    memory: MemorySnapshot,
    autoLearn: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable(onClick = onClick),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Edit,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.size(14.dp))
            Column(Modifier.weight(1f)) {
                Text("Personal Dictionary", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "${memory.vocab.size} words · ${memory.corrections.size} corrections · Auto-learn ${if (autoLearn) "on" else "off"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onClick) { Text("Manage") }
        }
    }
}

@Composable
private fun GroqKeyDialog(
    initial: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var key by remember(initial) { mutableStateOf(initial) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Groq API Key") },
        text = {
            Column {
                Text(
                    "Free key at console.groq.com/keys — gives 2,000+ dictations/day with Whisper v3 + Smart AI.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                val style = MaterialTheme.typography.bodyMedium
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    BasicTextField(
                        value = key,
                        onValueChange = {
                            key = it
                            testResult = null
                            testError = null
                        },
                        singleLine = true,
                        textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        decorationBox = { inner ->
                            Box {
                                if (key.isEmpty()) {
                                    Text(
                                        "gsk_...",
                                        style = style,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    )
                                }
                                inner()
                            }
                        },
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(
                        onClick = {
                            testing = true
                            testResult = null
                            testError = null
                            val candidate = key.trim()
                            scope.launch {
                                val res = withContext(Dispatchers.IO) { GroqClient.testConnection(candidate) }
                                testing = false
                                res.onSuccess { testResult = it }
                                    .onFailure { testError = it.message ?: "Connection failed" }
                            }
                        },
                        enabled = !testing && key.isNotBlank(),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text(if (testing) "Testing…" else "Test key") }
                    Spacer(Modifier.weight(1f))
                    if (key.isNotEmpty()) {
                        TextButton(onClick = { key = "" }) { Text("Clear") }
                    }
                }
                testResult?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                testError?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(key.trim()) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}

@Composable
private fun SetupRow(title: String, body: String, done: Boolean, action: String?, onAction: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { stateDescription = if (done) "Done" else "Not done" }
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(26.dp).clip(CircleShape).background(
                if (done) MaterialTheme.colorScheme.primary else Color.Transparent
            ).border(
                2.dp,
                if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            if (done) {
                Icon(
                    Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!done && action != null) {
            Spacer(Modifier.size(8.dp))
            FilledTonalButton(onClick = onAction, shape = RoundedCornerShape(14.dp)) { Text(action) }
        }
    }
}

@Composable
private fun TryCard(
    state: DictationState,
    onLearned: (List<LearnedChange>) -> Unit,
) {
    val ctx = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    var lastDictatedSnapshot by rememberSaveable { mutableStateOf<String?>(null) }
    val live = Murmur.state.collectAsState()
    val listening = state.phase == Phase.Listening || state.phase == Phase.Finishing
    val ready = state.phase == Phase.Ready

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp).animateContentSize()) {
            val style = MaterialTheme.typography.bodyLarge
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                decorationBox = { inner ->
                    Box {
                        if (text.isEmpty()) {
                            Text(
                                "Tap here and use the bubble, or tap the mic below",
                                style = style,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        inner()
                    }
                },
            )
            AnimatedVisibility(listening) {
                Column(Modifier.padding(top = 12.dp)) {
                    Waveform(
                        { live.value.levels },
                        Modifier.fillMaxWidth().height(28.dp),
                        color = MaterialTheme.colorScheme.primary,
                        bars = 48,
                    )
                    Spacer(Modifier.height(8.dp))
                    LiveText(live)
                }
            }
            val orig = lastDictatedSnapshot
            if (!listening && orig != null && text.isNotBlank() && text.trim() != orig.trim()) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Edited transcript",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        val learned = PersonalMemory.learnFromEdit(ctx, orig, text, autoLearned = false)
                        lastDictatedSnapshot = text
                        if (learned.isNotEmpty()) onLearned(learned)
                    }) { Text("Learn fix") }
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stats(state) ?: if (ready || listening || state.phase == Phase.Busy) "" else "Start Murmur to dictate",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                val bg by animateColorAsState(
                    when {
                        listening -> MaterialTheme.colorScheme.error
                        ready -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    label = "mic",
                )
                Box(
                    Modifier.size(56.dp).clip(CircleShape).background(bg).clickable(
                        enabled = ready || listening,
                        role = Role.Button,
                    ) {
                        val service = DictationService.instance ?: return@clickable
                        if (listening) service.finish()
                        else service.listen(beforeCursor = text.takeLast(120).takeIf { it.isNotBlank() }) { result ->
                            val combined = listOf(text.trimEnd(), result).filter { it.isNotEmpty() }.joinToString(" ")
                            text = combined
                            lastDictatedSnapshot = combined
                        }
                    }.semantics { contentDescription = if (listening) "Stop dictation" else "Dictate here" },
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        state.phase == Phase.Finishing -> CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.onError,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp),
                        )
                        listening -> Box(
                            Modifier.size(16.dp).clip(RoundedCornerShape(4.dp))
                                .background(MaterialTheme.colorScheme.onError)
                        )
                        else -> Icon(
                            painterResource(R.drawable.ic_mic),
                            contentDescription = null,
                            tint = if (ready) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveText(live: State<DictationState>) {
    val s = live.value
    val msg = when {
        s.phase == Phase.Finishing -> s.statusHint.ifBlank { "Polishing…" }
        s.partial.isNotBlank() -> s.partial
        else -> "Listening…"
    }
    Text(
        msg,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun seconds(ms: Long) = String.format(Locale.US, "%.1f s", ms / 1000f)

private fun stats(state: DictationState): String? {
    val audio = state.lastAudioMs ?: return null
    val latency = state.lastLatencyMs ?: return null
    val src = state.lastSource?.let { " · $it" }.orEmpty()
    return "Last: ${seconds(audio)} speech · ${latency} ms$src"
}

@Composable
private fun SpeedCard(speed: SpeedTestState, enabled: Boolean) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp).animateContentSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Offline speed test", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Benchmarks your local Nemotron model on a sample clip",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.size(8.dp))
                FilledTonalButton(
                    onClick = { speed.run() },
                    enabled = enabled && !speed.running,
                    shape = RoundedCornerShape(14.dp),
                ) { Text(if (speed.running) "Running…" else "Run") }
            }
            speed.result?.let { r ->
                Spacer(Modifier.height(14.dp))
                Text(
                    String.format(Locale.US, "%.0f× faster than real time", r.speedup),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "${seconds(r.audioMs)} of audio in ${seconds(r.decodeMs)}" +
                        (r.backend?.let { " on the ${it.label}" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "${seconds(r.cpuMs)} of processor time",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text("“${r.text}”", style = MaterialTheme.typography.bodySmall)
            }
            speed.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun AppearanceDialog(current: ThemeMode, onPick: (ThemeMode) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Appearance") },
        text = {
            Column(Modifier.selectableGroup()) {
                ThemeMode.entries.forEach { mode ->
                    val selected = mode == current
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
                            )
                            .selectable(selected, role = Role.RadioButton) { onPick(mode) }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ThemeSwatch(mode)
                        Spacer(Modifier.size(14.dp))
                        Text(mode.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        if (selected) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}

@Composable
private fun ThemeSwatch(mode: ThemeMode) {
    val light = Color(0xFFF4F4F6)
    val dark = Color(0xFF26272B)
    Box(
        Modifier
            .size(28.dp)
            .clip(CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
            .background(
                when (mode) {
                    ThemeMode.Light -> SolidColor(light)
                    ThemeMode.Dark -> SolidColor(dark)
                    ThemeMode.Amoled -> SolidColor(Color.Black)
                    ThemeMode.System -> Brush.horizontalGradient(0f to light, 0.5f to light, 0.5f to dark, 1f to dark)
                }
            )
    )
}
