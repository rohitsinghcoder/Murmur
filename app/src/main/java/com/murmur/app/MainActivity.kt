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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
            DictationService.refreshPendingRetry(applicationContext)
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

internal class SpeedTestState {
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
    val quota by GroqClient.quota.collectAsState()

    var appearanceOpen by remember { mutableStateOf(false) }
    var groqKeyOpen by remember { mutableStateOf(false) }
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var dictionaryOpen by rememberSaveable { mutableStateOf(false) }
    var retryingFailed by remember { mutableStateOf(false) }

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
    val setupAllDone = hasMic && (hasCloudKey || modelInstalled) && bubbleOn && batteryFree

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

            state.pendingRetryAudioMs?.let { pendingMs ->
                item(key = "pending-retry") {
                    PendingRetryCard(
                        audioMs = pendingMs,
                        retrying = retryingFailed,
                        onRetry = {
                            retryingFailed = true
                            DictationService.retryPending(ctx) { res ->
                                retryingFailed = false
                                res.onSuccess { text ->
                                    copyText(ctx, text)
                                    showMessage("Recovered & copied to clipboard")
                                }.onFailure { err ->
                                    showMessage(err.message ?: "Retry failed")
                                }
                            }
                        },
                        onDismiss = { DictationService.dismissPendingRetry(ctx) },
                    )
                }
            }

            if (!setupAllDone) {
                item(key = "setup-label") { SectionLabel("Setup") }
            }
            item(key = "setup") {
                SetupCard(allDone = setupAllDone) {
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

            item(key = "engine-label") { SectionLabel("Engine & Intelligence") }
            item(key = "engine") {
                EngineCard(
                    state = state,
                    engineMode = engineMode,
                    cleanupStyle = cleanupStyle,
                    cloudModel = cloudModel,
                    hasCloudKey = hasCloudKey,
                    maskedKey = maskedKey,
                    quota = quota,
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
                showMessage(if (newKey.isNotBlank()) "Groq API key encrypted & saved" else "Groq API key cleared")
            },
            onDismiss = { groqKeyOpen = false },
        )
    }
}
