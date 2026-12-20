package com.murmur.app

import android.animation.ValueAnimator
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.sin

private val coral = Color(0xFFFF916B)
private val surface = Brush.verticalGradient(listOf(Color.Black, Color(0xFF101012)))
private val rim = Brush.verticalGradient(listOf(Color(0x54FFFFFF), Color(0x19FFFFFF)))
private val badgeBrush = Brush.linearGradient(listOf(Color(0xFFFFB17D), Color(0xFFFF684E)))
private val stopBoxShape = RoundedCornerShape(3.dp)

@Composable
internal fun PillPreview(close: () -> Unit) {
    val start = remember { SystemClock.elapsedRealtime() }
    var expanded by remember { mutableStateOf(false) }
    var levels by remember { mutableStateOf(emptyList<Float>()) }
    LaunchedEffect(Unit) {
        while (true) {
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed >= 15000) break
            levels = (levels + .92f * abs(sin(elapsed / 290f) * sin(elapsed / 107f))).takeLast(12)
            delay(50)
        }
        close()
    }
    BackHandler(onBack = close)
    QuickPill(DictationState(phase = Phase.Listening, recordingStartedAt = start, levels = levels),
        busy = false, expanded = expanded, toggle = { expanded = !expanded },
        finish = close, cancel = close, preview = true)
}

/** Only System UI can reserve room among status icons. Never use the cutout as a drawing target. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickPill(
    state: DictationState,
    busy: Boolean,
    expanded: Boolean,
    toggle: () -> Unit,
    finish: () -> Unit,
    cancel: () -> Unit,
    modifier: Modifier = Modifier,
    preview: Boolean = false,
) {
    val listening = !busy && state.phase == Phase.Listening
    val label = when {
        preview -> "Preview · Mic off"
        listening -> "Listening"
        state.phase.isActive -> "Transcribing…"
        else -> "Preparing…"
    }
    val started = state.recordingStartedAt
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .965f else 1f,
        spring(dampingRatio = .78f, stiffness = 620f), label = "Press")
    val arrival = remember { Animatable(.82f) }
    LaunchedEffect(Unit) { arrival.animateTo(1f, spring(dampingRatio = .72f, stiffness = 360f)) }

    // One interruptible spring moves both edges, the badge and the waveform. The controls
    // are measured at their final width throughout, so text doesn't reflow while opening.
    val progress by animateFloatAsState(if (expanded) 1f else 0f,
        spring(dampingRatio = .8f, stiffness = 265f, visibilityThreshold = .001f), label = "Pill")
    val p = progress.coerceIn(0f, 1f)
    val details = ((p - .48f) / .52f).coerceIn(0f, 1f)
    val font = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val safe = WindowInsets.statusBarsIgnoringVisibility.union(WindowInsets.displayCutout)
        .union(WindowInsets.navigationBarsIgnoringVisibility)
    BoxWithConstraints(modifier.fillMaxSize().windowInsetsPadding(safe).padding(horizontal = 12.dp)
        .clickable(interactionSource = interaction, indication = null,
            onClickLabel = if (expanded) "Collapse controls" else "Expand controls", onClick = toggle),
        contentAlignment = Alignment.TopCenter) {
        val cardWidth = minOf(maxWidth, 332.dp)
        val compactWidth = minOf(cardWidth, (116 + 38 * (font - 1)).dp)
        val compactHeight = (30 + 15 * (font - 1)).dp
        val headerHeight = (68 + 36 * (font - 1)).dp
        val buttonHeight = (48 + 18 * (font - 1)).dp
        val shape = RoundedCornerShape(lerp(compactHeight / 2, 29.dp, p))
        val width = lerp(compactWidth, cardWidth, progress).coerceIn(compactWidth, maxWidth)
        val header = lerp(compactHeight, headerHeight, p)
        val hasText = state.partial.isNotBlank()
        val height = header + (buttonHeight + 14.dp + if (hasText) 44.dp else 0.dp) * p
        Column(Modifier.padding(top = 6.dp).width(width).height(height)
            .graphicsLayer {
                scaleX = scale * arrival.value
                scaleY = scale * arrival.value
                transformOrigin = TransformOrigin(.5f, 0f)
            }
            .shadow(lerp(4.dp, 18.dp, p), shape, clip = true)
            .background(surface).border(.7.dp, rim, shape)
            .verticalScroll(rememberScrollState(), enabled = expanded)) {
            Row(Modifier.fillMaxWidth().height(header)
                .padding(start = lerp(4.dp, 16.dp, p), end = lerp(10.dp, 18.dp, p)),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(lerp(22.dp, 40.dp, p))
                    .background(badgeBrush, RoundedCornerShape(lerp(8.dp, 14.dp, p))),
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_mic), label, Modifier.fillMaxSize(.68f), tint = Color.Black)
                }
                Box(Modifier.weight(1f).padding(start = lerp(8.dp, 12.dp, p))) {
                    if (details > 0f) {
                        Text(label, Modifier.align(Alignment.CenterStart)
                            .offset(y = (-10 * font).dp).graphicsLayer { alpha = details },
                            fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                            color = Color.White, maxLines = 1)
                    }
                    PillTimer(started, listening, p, font, Modifier.align(Alignment.CenterStart))
                }
                if (listening) {
                    Meter(
                        previewLevels = if (preview) state.levels else null,
                        modifier = Modifier.size(lerp(28.dp, 62.dp, p), lerp(18.dp, 30.dp, p)),
                    )
                } else {
                    CircularProgressIndicator(Modifier.size(lerp(15.dp, 22.dp, p)), color = coral, strokeWidth = 2.dp)
                }
            }
            if (details > 0f) {
                Column(Modifier.requiredWidth(cardWidth).padding(horizontal = 14.dp)
                    .graphicsLayer { alpha = details; translationY = (1f - details) * 6.dp.toPx() }) {
                    if (hasText && expanded) PrivateTranscript(state.partial)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledIconButton(onClick = cancel, enabled = expanded, modifier = Modifier.size(buttonHeight),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = Color(0xFF28282C), contentColor = Color.White)) {
                            Icon(Icons.Default.Close, "Cancel", Modifier.size(21.dp))
                        }
                        Button(onClick = finish, enabled = expanded && listening,
                            modifier = Modifier.weight(1f).height(buttonHeight),
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                            contentPadding = PaddingValues(horizontal = 10.dp)) {
                            Box(Modifier.size(12.dp).background(Color.Black, stopBoxShape))
                            Spacer(Modifier.width(10.dp))
                            Text(if (preview) "End preview" else "Finish & copy", fontWeight = FontWeight.SemiBold,
                                maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PillTimer(started: Long?, listening: Boolean, p: Float, font: Float, modifier: Modifier) {
    var seconds by remember(started) { mutableLongStateOf(0L) }
    LaunchedEffect(started, listening) {
        if (started == null || !listening) return@LaunchedEffect
        while (true) {
            val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
            seconds = elapsed / 1000L
            delay(1000L - elapsed % 1000L)
        }
    }
    val time = remember(seconds) { "%d:%02d".format(seconds / 60, seconds % 60) }
    Text(time, modifier.offset(y = (11 * p * font).dp),
        style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium,
            fontFeatureSettings = "tnum"), color = Color.White.copy(alpha = 1f - .3f * p),
        maxLines = 1)
}

/** Protect only the window showing actual speech. The controls remain screenshot-friendly. */
@Composable
private fun PrivateTranscript(text: String) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.height(44.dp)) {
        Text("View live text", color = coral)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Live text") },
        text = { Text(text.takeLast(500), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
    )
}

@Composable
private fun Meter(previewLevels: List<Float>?, modifier: Modifier) {
    val animate = remember { ValueAnimator.areAnimatorsEnabled() }
    val targets = remember { FloatArray(9) }
    val smoothed = remember { FloatArray(9) }
    var phase by remember { mutableFloatStateOf(0f) }
    var frameTick by remember { mutableLongStateOf(0L) }

    if (previewLevels != null) {
        for (i in 0..8) {
            targets[i] = previewLevels.getOrNull(previewLevels.lastIndex - 8 + i) ?: 0f
        }
    } else {
        LaunchedEffect(Unit) {
            Murmur.audioLevel.collect { level ->
                for (i in 0 until 8) targets[i] = targets[i + 1]
                targets[8] = level
                if (!animate) {
                    targets.copyInto(smoothed)
                    frameTick++
                }
            }
        }
    }

    LaunchedEffect(animate) {
        if (!animate) {
            targets.copyInto(smoothed)
            frameTick++
            return@LaunchedEffect
        }
        var lastNs = 0L
        val twoPi = (2.0 * Math.PI).toFloat()
        while (true) {
            withFrameNanos { now ->
                val dt = if (lastNs == 0L) 0.016f else ((now - lastNs) * 1e-9f).coerceIn(0.001f, 0.05f)
                lastNs = now
                phase = (phase + dt * twoPi / 1.3f) % twoPi
                val alpha = (1f - kotlin.math.exp(-dt * 18f)).coerceIn(0f, 1f)
                for (i in 0..8) {
                    smoothed[i] += (targets[i] - smoothed[i]) * alpha
                }
                frameTick = now
            }
        }
    }

    Canvas(modifier) {
        @Suppress("UNUSED_EXPRESSION")
        frameTick
        val step = size.width / 9
        val amp = smoothed[8]
        val curPhase = if (animate) phase else 0f
        val stroke = minOf(step * .62f, 3.dp.toPx())
        repeat(9) { index ->
            val h = size.height * meterHeight(index, smoothed[index], amp, curPhase)
            val x = step * (index + .5f)
            drawLine(coral, Offset(x, center.y - h), Offset(x, center.y + h), stroke, StrokeCap.Round)
        }
    }
}

/** Quiet input breathes gently. Speech adds the recent microphone envelope. */
internal fun meterHeight(index: Int, sample: Float, amplitude: Float, phase: Float): Float {
    val envelope = 1f - abs(index - 4) * .14f
    val ripple = .5f + .5f * sin(phase + index * 1.37f)
    val volume = (.35f * sample + .65f * amplitude).coerceIn(0f, 1f)
    return .045f + envelope * (.045f + .075f * ripple + volume * (.18f + .11f * ripple))
}
