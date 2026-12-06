package com.murmur.app

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

const val BUBBLE_HEIGHT_DP = 44
const val PILL_WIDTH_DP = 264
const val BUBBLE_MARGIN_DP = 8

private val Ink = Color(0xF51B1B1E)
private val Edge = Color(0x29FFFFFF)
private val Soft = Color(0xB3FFFFFF)
private val Warn = Color(0xFFFFB4AB)

private enum class Mark { Done, Error, Loading, Idle }

/**
 * Window 1: Fixed-size collapsed dot (`60dp x 60dp`, NEVER resized).
 * Eliminates SurfaceFlinger resize glitches on cancel/accept completely.
 */
@Composable
fun BubbleDot(
    visible: Boolean,
    insertedTick: Int,
    errorTick: Int,
    onTap: () -> Unit,
    onDragStart: () -> Unit,
    onDrag: () -> Unit,
    onDragEnd: () -> Unit,
    onSwitchSide: () -> Unit,
    onClose: () -> Unit,
) {
    val phase by remember { Murmur.state.map { it.phase }.distinctUntilChanged() }
        .collectAsState(Murmur.state.value.phase)
    val showDone = rememberTransientTick(insertedTick, 1000L)
    val showError = rememberTransientTick(errorTick, 1600L)

    val shape = CircleShape
    val touches = remember { MutableInteractionSource() }
    val label = when (phase) {
        Phase.Off -> "Murmur is off. Open Murmur"
        Phase.Loading, Phase.Busy -> "Murmur is loading"
        else -> "Dictate"
    }

    Box(
        Modifier
            .fillMaxSize()
            .then(
                if (!visible) Modifier.clearAndSetSemantics {} else Modifier
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { onDragStart() },
                            onDragEnd = onDragEnd,
                            onDragCancel = onDragEnd,
                        ) { change, _ ->
                            change.consume()
                            onDrag()
                        }
                    }
                    .semantics {
                        contentDescription = label
                        role = Role.Button
                        customActions = listOf(
                            CustomAccessibilityAction("Move to the other side") { onSwitchSide(); true },
                            CustomAccessibilityAction("Close bubble") { onClose(); true },
                        )
                    }
                    .clickable(
                        interactionSource = touches,
                        indication = null,
                        onClick = onTap,
                    )
            )
            .padding(BUBBLE_MARGIN_DP.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedVisibility(
            visible,
            enter = fadeIn(tween(130)) + scaleIn(tween(170), initialScale = 0.82f),
            exit = fadeOut(tween(110)) + scaleOut(tween(110), targetScale = 0.9f),
        ) {
            Box(
                Modifier
                    .size(BUBBLE_HEIGHT_DP.dp)
                    .shadow(6.dp, shape)
                    .clip(shape)
                    .background(Ink)
                    .border(1.dp, Edge, shape)
                    .indication(touches, ripple(color = Color.White)),
                contentAlignment = Alignment.Center,
            ) {
                DotMark(phase, showDone, showError)
            }
        }
    }
}

/**
 * Window 2: Fixed-size expanded pill (`280dp x 60dp`, NEVER resized).
 *
 * Smoothly expands from the exact screen pixel of [BubbleDot] (`dotOffsetPx`) to the full
 * pill width and shrinks right back to `dotOffsetPx` before handing off cleanly to [BubbleDot].
 * Because neither window ever changes size, SurfaceFlinger never rescales or jumps sideways.
 */
@Composable
fun BubblePill(
    active: Boolean,
    sessionGen: Int,
    growRight: Boolean,
    dotOffsetPx: Int,
    insertedTick: Int,
    errorTick: Int,
    onStop: () -> Unit,
    onCancel: () -> Unit,
    onDragStart: () -> Unit,
    onDrag: () -> Unit,
    onDragEnd: () -> Unit,
    onPillPainted: (Int) -> Unit,
    onCollapsed: (Int) -> Unit,
) {
    val phase by remember { Murmur.state.map { it.phase }.distinctUntilChanged() }
        .collectAsState(Murmur.state.value.phase)
    val showDone = rememberTransientTick(insertedTick, 1000L)
    val showError = rememberTransientTick(errorTick, 1600L)

    // Single normalized expansion progress: 0f = exact 44dp dot at dotOffsetPx, 1f = full 264dp pill.
    val progress = remember { Animatable(0f) }
    val contentAlpha = remember { Animatable(0f) }
    val markAlpha = remember { Animatable(1f) }

    LaunchedEffect(active, sessionGen) {
        if (active) {
            if (progress.value < 0.02f) {
                markAlpha.snapTo(1f)
                contentAlpha.snapTo(0f)
                withFrameNanos {}
                withFrameNanos {}
                onPillPainted(sessionGen)
            }
            coroutineScope {
                launch { markAlpha.animateTo(0f, tween(65)) }
                launch { progress.animateTo(1f, tween(230, easing = FastOutSlowInEasing)) }
                launch {
                    delay(95)
                    contentAlpha.animateTo(1f, tween(135))
                }
            }
        } else if (sessionGen > 0) {
            // Staged collapse: fade inner controls → smoothly glide back to dotOffsetPx → reveal mark → hand off.
            contentAlpha.animateTo(0f, tween(65))
            coroutineScope {
                launch { progress.animateTo(0f, tween(200, easing = FastOutSlowInEasing)) }
                launch {
                    delay(125)
                    markAlpha.animateTo(1f, tween(90))
                }
            }
            withFrameNanos {}
            onCollapsed(sessionGen)
        }
    }

    val density = LocalDensity.current
    val dotPx = with(density) { BUBBLE_HEIGHT_DP.dp.toPx() }
    val pillPx = with(density) { PILL_WIDTH_DP.dp.toPx() }
    val t = progress.value.coerceIn(0f, 1f)
    val widthDp = with(density) { (dotPx + (pillPx - dotPx) * t).toDp() }
    val leftOffsetPx = ((1f - t) * dotOffsetPx).roundToInt()

    val shape = RoundedCornerShape(BUBBLE_HEIGHT_DP.dp / 2)
    val touches = remember { MutableInteractionSource() }

    Box(
        Modifier
            .fillMaxSize()
            .padding(BUBBLE_MARGIN_DP.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset { IntOffset(leftOffsetPx, 0) }
                .width(widthDp)
                .height(BUBBLE_HEIGHT_DP.dp)
                .shadow(6.dp, shape)
                .clip(shape)
                .background(Ink)
                .border(1.dp, Edge, shape)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { onDragStart() },
                        onDragEnd = onDragEnd,
                        onDragCancel = onDragEnd,
                    ) { change, _ ->
                        change.consume()
                        onDrag()
                    }
                }
                .indication(touches, ripple(color = Color.White)),
            contentAlignment = if (growRight) Alignment.CenterStart else Alignment.CenterEnd,
        ) {
            if (contentAlpha.value > 0.01f) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .wrapContentWidth(if (growRight) Alignment.Start else Alignment.End, unbounded = true)
                        .requiredWidth(PILL_WIDTH_DP.dp)
                        .alpha(contentAlpha.value),
                ) {
                    ListeningPill(
                        active = active,
                        stopFirst = growRight,
                        onCancel = { if (Murmur.state.value.phase.isActive) onCancel() },
                        onStop = { if (Murmur.state.value.phase.isActive) onStop() },
                    )
                }
            }
            if (markAlpha.value > 0.01f) {
                Box(
                    Modifier.size(BUBBLE_HEIGHT_DP.dp).alpha(markAlpha.value),
                    contentAlignment = Alignment.Center,
                ) {
                    DotMark(phase, showDone, showError)
                }
            }
        }
    }
}

@Composable
private fun rememberTransientTick(tick: Int, durationMs: Long): Boolean {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(tick) {
        if (tick > 0) {
            shown = true
            delay(durationMs)
            shown = false
        }
    }
    return shown
}

@Composable
private fun DotMark(phase: Phase, showDone: Boolean, showError: Boolean) {
    val mark = when {
        showDone -> Mark.Done
        showError -> Mark.Error
        phase == Phase.Loading || phase == Phase.Busy -> Mark.Loading
        else -> Mark.Idle
    }
    Crossfade(mark, animationSpec = tween(150), label = "mark") { m ->
        Box(Modifier.size(BUBBLE_HEIGHT_DP.dp), contentAlignment = Alignment.Center) {
            when (m) {
                Mark.Done -> Icon(
                    Icons.Rounded.Check, "Inserted",
                    tint = Color.White, modifier = Modifier.size(22.dp),
                )
                Mark.Error -> Icon(
                    Icons.Rounded.Warning, "Couldn't dictate",
                    tint = Warn, modifier = Modifier.size(20.dp),
                )
                Mark.Loading -> CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp),
                )
                Mark.Idle -> MurmurMark(
                    color = if (phase == Phase.Off) Soft.copy(alpha = 0.4f) else Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * Inside of the listening pill. [stopFirst] puts the stop button on the left when the bubble
 * sits on the left side of the screen, so tapping the same spot starts and stops dictation.
 */
@Composable
private fun ListeningPill(
    active: Boolean,
    stopFirst: Boolean,
    onCancel: () -> Unit,
    onStop: () -> Unit,
) {
    val state by Murmur.state.collectAsState()
    var shownPartial by remember { mutableStateOf("") }
    var shownHint by remember { mutableStateOf("") }
    var shownFinishing by remember { mutableStateOf(false) }
    if (active) {
        shownPartial = state.partial
        shownHint = state.statusHint
        shownFinishing = state.phase == Phase.Finishing
    }

    // Live elapsed timer ("0:04") shown while recording in Cloud mode before words arrive.
    var elapsedSec by remember { mutableIntStateOf(0) }
    LaunchedEffect(active, state.recordingStartedAt) {
        val started = state.recordingStartedAt
        if (active && started != null) {
            while (true) {
                elapsedSec = ((SystemClock.elapsedRealtime() - started) / 1000L).toInt().coerceAtLeast(0)
                delay(500)
            }
        } else {
            elapsedSec = 0
        }
    }

    val subtitle = when {
        shownFinishing -> shownHint.ifBlank { "Polishing…" }
        shownPartial.isNotBlank() -> shownPartial.takeLast(60)
        elapsedSec > 0 -> "Listening · ${elapsedSec / 60}:${(elapsedSec % 60).toString().padStart(2, '0')}"
        else -> "Listening…"
    }

    Row(
        Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (stopFirst) StopButton(shownFinishing, onStop) else CancelButton(onCancel)
        Column(Modifier.weight(1f)) {
            LiveWaveform(Modifier.fillMaxWidth().height(14.dp), frozen = !active)
            Spacer(Modifier.height(1.dp))
            Text(
                subtitle,
                color = if (shownPartial.isBlank() || shownFinishing) Soft else Color.White,
                // Fixed dp-scaled font so Android's font-size setting can't clip inside the 44dp pill.
                fontSize = with(LocalDensity.current) { 11.dp.toSp() },
                lineHeight = with(LocalDensity.current) { 14.dp.toSp() },
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
        }
        if (stopFirst) CancelButton(onCancel) else StopButton(shownFinishing, onStop)
    }
}

@Composable
private fun CancelButton(onCancel: () -> Unit) {
    Box(
        Modifier
            .size(BUBBLE_HEIGHT_DP.dp)
            .clip(CircleShape)
            .clickable(onClick = onCancel),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Rounded.Close, "Cancel dictation", tint = Soft, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun StopButton(finishing: Boolean, onStop: () -> Unit) {
    Box(
        Modifier
            .size(BUBBLE_HEIGHT_DP.dp)
            .clip(CircleShape)
            .semantics {
                contentDescription = if (finishing) "Typing what you said" else "Stop and type"
            }
            .clickable(enabled = !finishing, onClick = onStop),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(32.dp).clip(CircleShape).background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            if (finishing) {
                CircularProgressIndicator(color = Ink, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
            } else {
                Box(Modifier.size(11.dp).clip(RoundedCornerShape(3.dp)).background(Ink))
            }
        }
    }
}

/** Reads only the waveform levels so 20 Hz updates only redraw the canvas, not the whole pill. */
@Composable
private fun LiveWaveform(modifier: Modifier, frozen: Boolean) {
    val live = remember { Murmur.state.map { it.levels } }.collectAsState(emptyList())
    var last by remember { mutableStateOf(emptyList<Float>()) }
    if (!frozen) last = live.value
    Waveform({ if (frozen) last else live.value }, modifier)
}

/** Scrolling level meter: one rounded bar per recent audio chunk, newest on the right. */
@Composable
fun Waveform(levels: () -> List<Float>, modifier: Modifier, color: Color = Color.White, bars: Int = 28) {
    Canvas(modifier) {
        val gap = size.width / bars
        val stroke = gap * 0.55f
        val shown = levels().takeLast(bars)
        val offset = bars - shown.size
        for (i in 0 until bars) {
            val level = if (i >= offset) shown[i - offset] else 0f
            val h = (size.height * (0.12f + 0.88f * level)).coerceAtMost(size.height)
            val x = gap * i + gap / 2
            val alpha = if (i >= offset) 0.95f else 0.25f
            drawLine(
                color.copy(alpha = alpha),
                Offset(x, (size.height - h) / 2),
                Offset(x, (size.height + h) / 2),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Murmur's mark: five symmetric rounded bars, matching the app icon. */
@Composable
fun MurmurMark(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val heights = floatArrayOf(0.3f, 0.65f, 1f, 0.65f, 0.3f)
        val gap = size.width / heights.size
        val stroke = gap * 0.55f
        val maxHalf = (size.height - stroke) / 2
        heights.forEachIndexed { i, h ->
            val x = gap * i + gap / 2
            val half = maxHalf * h
            drawLine(
                color,
                Offset(x, size.height / 2 - half),
                Offset(x, size.height / 2 + half),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Size of the close target's window; the circle inside grows when the bubble is over it. */
const val CLOSE_TARGET_DP = 112

/** Drop zone at the bottom of the screen, shown while the bubble is dragged. */
@Composable
fun CloseTarget(visible: Boolean, armed: Boolean) {
    val scale by animateFloatAsState(if (armed) 1.25f else 1f, tween(140), label = "armed")
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AnimatedVisibility(
            visible,
            enter = fadeIn(tween(140)) + scaleIn(tween(180), initialScale = 0.6f),
            exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.8f),
        ) {
            Box(
                Modifier
                    .size(56.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale }
                    .shadow(6.dp, CircleShape)
                    .clip(CircleShape)
                    .background(if (armed) Color.White else Ink)
                    .border(1.dp, Edge, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Close, "Close bubble",
                    tint = if (armed) Ink else Color.White, modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}
