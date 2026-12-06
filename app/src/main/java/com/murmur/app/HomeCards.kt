package com.murmur.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun seconds(ms: Long) = String.format(Locale.US, "%.1f s", ms / 1000f)

internal fun maskApiKey(key: String): String {
    val k = key.trim()
    if (k.length < 10) return if (k.isEmpty()) "Not set" else "••••"
    return "${k.take(6)}••••${k.takeLast(4)}"
}

@Composable
internal fun Header(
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
internal fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp),
    )
}

@Composable
internal fun StatusCard(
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
                            Phase.Listening -> if (state.isVoiceEdit) "Voice editing…" else "Listening…"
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
                        ?: "Tap or hold the bubble · highlight text to edit"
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
internal fun PendingRetryCard(
    audioMs: Long,
    retrying: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.Refresh,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "Unsent recording (${seconds(audioMs)})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    "Retry to transcribe & copy to clipboard",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                )
            }
            TextButton(onClick = onDismiss, enabled = !retrying) {
                Text("Dismiss", color = MaterialTheme.colorScheme.onErrorContainer)
            }
            FilledTonalButton(
                onClick = onRetry,
                enabled = !retrying,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(if (retrying) "…" else "Retry")
            }
        }
    }
}

@Composable
internal fun EngineCard(
    state: DictationState,
    engineMode: EngineMode,
    cleanupStyle: CleanupStyle,
    cloudModel: CloudModel,
    hasCloudKey: Boolean,
    maskedKey: String,
    quota: QuotaStatus,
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
    var autoTone by remember { mutableStateOf(Prefs.autoAdaptTone(ctx)) }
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

                    if (cleanupStyle != CleanupStyle.Exact) {
                        Spacer(Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Adapt tone by app", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                Text(
                                    "Casual in chat, crisp in email, verbatim tech terms in Termux",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.size(12.dp))
                            Switch(
                                checked = autoTone,
                                onCheckedChange = { on ->
                                    autoTone = on
                                    Prefs.setAutoAdaptTone(ctx, on)
                                },
                            )
                        }
                    }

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
                        if (cloudModel == CloudModel.Accurate) "Highest accuracy for fast speech & accents (~0.4 s). Auto-fails over to Turbo."
                        else "Ultra-fast (~0.25 s). Auto-fails over to Whisper v3.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(16.dp))
                    val quotaSummary = listOfNotNull(
                        quota.sttRemaining?.let { "${"%,d".format(it)} STT" },
                        quota.llmRemaining?.let { "${"%,d".format(it)} AI" },
                    ).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { "$it left today" }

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
                                if (hasCloudKey) listOfNotNull(maskedKey, quotaSummary).joinToString(" · ")
                                else "Not set",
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
        }
    }
}

@Composable
internal fun DictionarySummaryCard(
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
internal fun SetupCard(
    allDone: Boolean,
    content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable(allDone) { mutableStateOf(!allDone) }
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().animateContentSize(),
    ) {
        Column(Modifier.padding(vertical = 6.dp)) {
            if (allDone) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(26.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.size(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text("All set", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Mic, Cloud AI, bubble & battery ready · Quick Tile available",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (expanded) "Hide" else "Details",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            AnimatedVisibility(expanded) {
                Column { content() }
            }
        }
    }
}

@Composable
internal fun SetupRow(title: String, body: String, done: Boolean, action: String?, onAction: () -> Unit) {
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
internal fun TryCard(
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
                                "Tap here to test the bubble (hold to talk, or highlight text to voice-edit)",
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
        s.isVoiceEdit -> "Speak how to edit selection…"
        s.partial.isNotBlank() -> s.partial
        else -> "Listening…"
    }
    Text(
        msg,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun stats(state: DictationState): String? {
    val audio = state.lastAudioMs ?: return null
    val latency = state.lastLatencyMs ?: return null
    val src = state.lastSource?.let { " · $it" }.orEmpty()
    return "Last: ${seconds(audio)} speech · ${latency} ms$src"
}

@Composable
internal fun SpeedCard(speed: SpeedTestState, enabled: Boolean) {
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
internal fun GroqKeyDialog(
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
                    "Free key at console.groq.com/keys — encrypted on-device via Android Keystore.",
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
internal fun AppearanceDialog(current: ThemeMode, onPick: (ThemeMode) -> Unit, onDismiss: () -> Unit) {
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
