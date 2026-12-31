package com.murmur.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlin.math.*

class MainActivity : ComponentActivity() {
    private var resumeCount by mutableIntStateOf(0)
    private var homeVisible = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (homeVisible && hasWindowFocus() && !Murmur.state.value.phase.isActive &&
            SnapKey.handle(this, event) {
                startActivity(Intent(this, QuickDictateActivity::class.java))
            }) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var theme by remember { mutableStateOf(Prefs.theme(this)) }
            MurmurTheme(theme) {
                Surface(Modifier.fillMaxSize()) {
                    Dashboard(resumeCount, theme,
                        onTheme = { theme = it; Prefs.setTheme(this, it) },
                        onHomeVisible = { homeVisible = it })
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeCount++
    }
}

private enum class Page { Home, History, Dictionary, Settings, Permissions }

@Composable
private fun Dashboard(resume: Int, theme: ThemeMode, onTheme: (ThemeMode) -> Unit, onHomeVisible: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val state by Murmur.state.collectAsState()
    val history by History.items.collectAsState()
    val loaded by History.loaded.collectAsState()
    val memory by PersonalMemory.snapshot.collectAsState()
    val time = remember { android.text.format.DateFormat.getTimeFormat(ctx) }
    var autoLearn by remember { mutableStateOf(Prefs.autoLearn(ctx)) }
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var previewPill by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    var retrying by remember { mutableStateOf(false) }
    SideEffect { onHomeVisible(page == Page.Home && !waiting && !retrying) }
    val provider = remember(page) { Prefs.provider(ctx) }
    val model by ModelInstaller.status.collectAsState()
    val keyRev by Prefs.keyRevision.collectAsState()
    val configured = remember(page, model, keyRev) {
        if (provider == Provider.Offline) Engine.isModelInstalled(ctx) else Prefs.useCloud(ctx)
    }
    val imm = remember { ctx.getSystemService(InputMethodManager::class.java) }
    val keyboard = remember(resume) { imm.enabledInputMethodList.any { it.packageName == ctx.packageName } }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    fun notify(message: String) = Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    fun copy(d: Dictation) { copyText(ctx, d.text) }
    fun edit(d: Dictation, text: String) {
        History.updateText(ctx, d.id, text)
        if (autoLearn) PersonalMemory.load(ctx)
        val before = PersonalMemory.snapshot.value
        val learned = if (autoLearn) PersonalMemory.learnFromEdit(ctx, d.text, text) else emptyList()
        if (learned.isEmpty()) return notify("Saved")
        val after = PersonalMemory.snapshot.value
        scope.launch {
            val message = "Learned " + learned.joinToString(limit = 2) { it.display }
            if (snackbar.showSnackbar(message, "Undo learning", duration = SnackbarDuration.Long) ==
                SnackbarResult.ActionPerformed && !PersonalMemory.undoLearning(ctx, before, after)) {
                notify("Dictionary has changed. Review it in Dictionary.")
            }
        }
    }
    fun delete(d: Dictation) {
        History.delete(ctx, d.id)
        scope.launch {
            if (snackbar.showSnackbar("Dictation deleted", "Undo", duration = SnackbarDuration.Short) ==
                SnackbarResult.ActionPerformed) History.restore(ctx, d)
        }
    }
    fun start(record: Boolean) {
        if (!configured) { page = Page.Settings; return }
        Murmur.update { it.copy(error = null) }
        waiting = record
        runCatching { DictationService.start(ctx) }.onFailure {
            waiting = false
            notify("Open Murmur and allow microphone access.")
        }
    }
    var recordAfterGrant by remember { mutableStateOf(false) }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start(recordAfterGrant)
        else notify("Allow microphone access in Android app settings to dictate.")
    }
    fun activate(record: Boolean) {
        if (!configured) { page = Page.Settings; return }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start(record) else {
            recordAfterGrant = record
            grant.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            Prefs.warmCache(ctx.applicationContext)
            History.load(ctx.applicationContext)
            PersonalMemory.load(ctx.applicationContext)
            DictationService.refreshPendingRetry(ctx.applicationContext)
        }
    }
    LaunchedEffect(resume, provider) {
        if (provider != Provider.Offline) {
            val st = Prefs.keyStatus(ctx, provider)
            if (st == KeyStatus.Unknown || st == KeyStatus.Failed) {
                withContext(Dispatchers.IO) { Prefs.apiKey(ctx.applicationContext, provider) }
            }
        }
    }
    LaunchedEffect(waiting, state.phase, state.error) {
        if (waiting && state.phase == Phase.Ready) {
            waiting = false
            DictationService.instance?.listen { }
        } else if (state.phase == Phase.Off && state.error != null) waiting = false
    }
    BackHandler(page != Page.Home) { page = if (page == Page.Permissions) Page.Settings else Page.Home }
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        when (page) {
            Page.History -> HistoryScreen(history, loaded, time, { page = Page.Home },
                ::copy, ::edit, ::delete, { History.clear(ctx) })
            Page.Dictionary -> DictionaryScreen(memory, autoLearn, {
                autoLearn = it
                Prefs.setAutoLearn(ctx, it)
            }, { page = Page.Home }, ::notify)
            Page.Settings -> SettingsPage(theme, onTheme, keyboard, resume, { previewPill = true },
                { page = Page.Home }, { page = Page.Permissions })
            Page.Permissions -> PermissionsScreen(resume, keyboard, { page = Page.Settings }, { page = Page.Settings })
            Page.Home -> HomeContent(
                state = state,
                provider = provider,
                language = remember(page, provider, state.phase) { Prefs.language(ctx).label },
                configured = configured,
                keyboard = keyboard,
                waiting = waiting,
                retrying = retrying,
                loaded = loaded,
                history = history,
                timeFormat = time,
                onSettings = { page = Page.Settings },
                onTapRecorder = {
                    if (state.phase == Phase.Listening) DictationService.instance?.finish() else activate(true)
                },
                onRetryPending = { clip ->
                    retrying = true
                    DictationService.retryPending(ctx, clip) { result ->
                        retrying = false
                        result.onSuccess {
                            Murmur.update { s -> s.copy(error = null) }
                        }.onFailure { notify("Couldn’t transcribe. The clip is still saved.") }
                    }
                },
                onDiscardPending = { DictationService.dismissPendingRetry(ctx, it) },
                onPrimaryKeyboard = {
                    when {
                        !configured -> page = Page.Settings
                        !keyboard -> ctx.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                        else -> imm.showInputMethodPicker()
                    }
                },
                onToggleMic = {
                    if (state.phase == Phase.Off) activate(false) else DictationService.stop(ctx)
                },
                onDictionary = { page = Page.Dictionary },
                onHistory = { page = Page.History },
                onCopy = ::copy,
                onEdit = ::edit,
                onDelete = ::delete,
            )
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
    if (previewPill) PillPreview { previewPill = false }
}

@Composable
internal fun HomeContent(
    state: DictationState,
    provider: Provider,
    language: String,
    configured: Boolean,
    keyboard: Boolean,
    waiting: Boolean,
    retrying: Boolean,
    loaded: Boolean,
    history: List<Dictation>,
    timeFormat: java.text.DateFormat,
    onSettings: () -> Unit = {},
    onTapRecorder: () -> Unit = {},
    onRetryPending: (PendingClip) -> Unit = {},
    onDiscardPending: (PendingClip) -> Unit = {},
    onPrimaryKeyboard: () -> Unit = {},
    onToggleMic: () -> Unit = {},
    onDictionary: () -> Unit = {},
    onHistory: () -> Unit = {},
    onCopy: (Dictation) -> Unit = {},
    onEdit: (Dictation, String) -> Unit = { _, _ -> },
    onDelete: (Dictation) -> Unit = {},
) {
    val recent = remember(history) { history.take(5) }
    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Logo(Modifier.size(34.dp, 32.dp))
                Spacer(Modifier.width(10.dp))
                Text("Murmur", fontSize = 26.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = (-0.9).sp, modifier = Modifier.weight(1f))
                IconButton(onClick = onSettings, enabled = !state.phase.isActive && !waiting && !retrying) {
                    Icon(Icons.Default.Settings, "Settings")
                }
            }
        }
        item(key = "recorder") {
            Recorder(
                state = state,
                provider = provider,
                configured = configured,
                waiting = waiting || retrying,
                language = language,
                tap = onTapRecorder,
            )
        }
        if (state.error != null) item(key = "error") { Text(state.error.orEmpty(), color = MaterialTheme.colorScheme.error) }
        if (!state.phase.isActive && state.pendingClips.isNotEmpty()) item(key = "retry") {
            Panel {
                Text("Saved for retry · ${state.pendingClips.size}", fontWeight = FontWeight.SemiBold)
                Caption("Newest first. Retry uses your current provider and saves to History.")
                for (clip in state.pendingClips) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val seconds = (clip.audioMs + 500) / 1000
                        Text("${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')} · " +
                            (clip.language?.label ?: "Previous"), Modifier.weight(1f))
                        TextButton(enabled = !retrying, onClick = { onRetryPending(clip) }) { Text("Retry") }
                        TextButton(enabled = !retrying, onClick = { onDiscardPending(clip) }) { Text("Discard") }
                    }
                }
                if (retrying) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        if (!state.phase.isActive) item(key = "keyboard") {
            Panel {
                Text("Voice keyboard", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                Caption(when {
                    !configured -> "Set up a transcription provider to start dictating."
                    !keyboard -> "Type directly in apps, then return to your usual keyboard. No Accessibility service required."
                    else -> "Switch to Murmur Voice to insert directly, or use Quick Dictate with Gboard."
                })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onPrimaryKeyboard) {
                        Text(if (!configured) "Set up" else if (!keyboard) "Enable keyboard" else "Choose keyboard")
                    }
                    if (configured) TextButton(onClick = onToggleMic) {
                        Text(if (state.phase == Phase.Off) "Enable mic" else "Turn off mic")
                    }
                }
            }
        }
        item(key = "recent-header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Recent", fontWeight = FontWeight.SemiBold, fontSize = 20.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onDictionary) { Text("Dictionary") }
                TextButton(onClick = onHistory) { Text("See all") }
            }
        }
        if (loaded && history.isEmpty()) item(key = "empty") {
            Panel { Caption("Your dictations will appear here. Tap to copy or hold to edit and share.") }
        }
        items(recent, key = { it.id }) { d ->
            DictationRow(d, Modifier.fillMaxWidth(), timeFormat, { onCopy(d) }, { onEdit(d, it) }, { onDelete(d) })
        }
    }
}

private val PanelShape = RoundedCornerShape(24.dp)
private val RecorderShape = RoundedCornerShape(30.dp)
private val StopDotShape = RoundedCornerShape(3.dp)
private val RecorderBgBrush = Brush.linearGradient(listOf(Color(0xFF373532), Color(0xFF202120)))

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(19.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
    }
}

@Composable
internal fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private val Coral = Color(0xFFFF885F)

@Composable
private fun Logo(modifier: Modifier) {
    Canvas(modifier) {
        val bars = 7
        val step = size.width / bars
        repeat(bars) { i ->
            val x = (i + .5f) * step
            val t = (i + .5f) / bars
            val amplitude = .12f + .85f * sin(t * PI).toFloat().pow(2) * (.24f + .76f * abs(cos(t * 15.3f)))
            val h = (size.height - step * .6f) * amplitude / 2
            drawLine(Coral.copy(alpha = .54f + .46f * sin(t * PI).toFloat()),
                Offset(x, center.y - h), Offset(x, center.y + h), step * .54f, StrokeCap.Round)
        }
    }
}

@Composable
private fun ElapsedTimer(startedAt: Long?, active: Boolean, fallback: String) {
    var seconds by remember(startedAt) { mutableLongStateOf(0L) }
    LaunchedEffect(startedAt, active) {
        val since = startedAt ?: return@LaunchedEffect
        if (!active) return@LaunchedEffect
        while (true) {
            val elapsed = (SystemClock.elapsedRealtime() - since).coerceAtLeast(0L)
            seconds = elapsed / 1000L
            delay(1000L - elapsed % 1000L)
        }
    }
    val label = if (active) "%d:%02d".format(seconds / 60, seconds % 60) else fallback
    Text(label, color = Color(0xFFD4D0C8))
}

@Composable
private fun LiveWave(active: Boolean) {
    var waveView by remember { mutableStateOf<VoiceWaveView?>(null) }
    LaunchedEffect(waveView, active) {
        val v = waveView ?: return@LaunchedEffect
        if (!active) {
            v.update(false, 0f)
            return@LaunchedEffect
        }
        Murmur.audioLevel.collect { level ->
            v.update(true, level)
        }
    }
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { VoiceWaveView(it).also { view -> waveView = view } },
        modifier = Modifier.fillMaxWidth().height(77.dp),
        update = { view ->
            if (waveView !== view) waveView = view
            if (!active) view.update(false, 0f)
        },
    )
}

@Composable
internal fun Recorder(
    state: DictationState,
    provider: Provider,
    configured: Boolean,
    waiting: Boolean,
    quick: Boolean = false,
    language: String? = null,
    cancel: () -> Unit = { DictationService.instance?.cancel() },
    tap: () -> Unit,
) {
    val phase = state.phase
    val ctx = LocalContext.current
    val languageLabel = language ?: remember(provider, configured, phase) { Prefs.language(ctx).label }
    val busy = waiting || phase == Phase.Finishing || phase == Phase.Busy || phase == Phase.Loading
    Column(Modifier.fillMaxWidth().background(RecorderBgBrush, RecorderShape).padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(17.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (provider == Provider.Live) "Gemini Live" else provider.label, color = Color.White, fontWeight = FontWeight.Medium)
            Spacer(Modifier.weight(1f))
            ElapsedTimer(state.recordingStartedAt, phase.isActive, languageLabel)
        }
        LiveWave(active = phase == Phase.Listening)
        if (state.partial.isNotBlank()) Text(state.partial.takeLast(160), color = Color.White)
        Button(onClick = tap, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Coral, contentColor = Color(0xFF301D16),
                disabledContainerColor = Color(0xFF494846), disabledContentColor = Color.White)) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
            else if (phase == Phase.Listening) Box(Modifier.size(16.dp).background(Color(0xFF301D16), StopDotShape))
            else Icon(painterResource(R.drawable.ic_mic), null)
            Spacer(Modifier.width(10.dp))
            Text(when {
                busy -> state.statusHint.ifBlank { "Preparing…" }
                phase == Phase.Listening -> if (quick) "Finish & copy" else "Finish dictation"
                !configured -> "Set up dictation"
                else -> "Start dictation"
            }, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        if (phase.isActive || quick) TextButton(onClick = cancel) { Text("Cancel", color = Color.White) }
        else Text(if (configured) state.lastSource?.let { "Last used  ·  $it" } ?: "Up to 5 minutes per recording"
            else "Connect a key or download an offline model", color = Color(0xFFD4D0C8), fontSize = 13.sp)
    }
}
