package com.murmur.app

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
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

const val BUBBLE_HEIGHT_DP = 44
/** Compact Wispr-Flow-style capsule width: [Cancel] + 9-bar live voice equalizer + [Stop]. */
const val PILL_WIDTH_DP = 152
const val BUBBLE_MARGIN_DP = 8

private val Ink = Color(0xF7161619)
private val Edge = Color(0x26FFFFFF)
private val SubtleBtn = Color(0x1CFFFFFF)
private val Soft = Color(0xCCFFFFFF)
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
 * Window 2: Fixed-size compact listening capsule (`168dp x 60dp`, NEVER resized).
 *
 * Smoothly expands from the exact screen pixel of [BubbleDot] (`dotOffsetPx`) to the compact
 * capsule width and shrinks right back to `dotOffsetPx` before handing off cleanly to [BubbleDot].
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
                launch { markAlpha.animateTo(0f, tween(60)) }
                launch { progress.animateTo(1f, tween(200, easing = FastOutSlowInEasing)) }
                launch {
                    delay(80)
                    contentAlpha.animateTo(1f, tween(120))
                }
            }
        } else if (sessionGen > 0) {
            contentAlpha.animateTo(0f, tween(60))
            coroutineScope {
                launch { progress.animateTo(0f, tween(180, easing = FastOutSlowInEasing)) }
                launch {
                    delay(105)
                    markAlpha.animateTo(1f, tween(85))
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
                    CompactListeningPill(
                        active = active,
                        finishing = phase == Phase.Finishing,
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
                    tint = Color.White, modifier = Modifier.size(21.dp),
                )
                Mark.Error -> Icon(
                    Icons.Rounded.Warning, "Couldn't dictate",
                    tint = Warn, modifier = Modifier.size(19.dp),
                )
                Mark.Loading -> CircularProgressIndicator(
                    color = Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp),
                )
                Mark.Idle -> MurmurMark(
                    color = if (phase == Phase.Off) Soft.copy(alpha = 0.4f) else Color.White,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}

/**
 * Compact Wispr-Flow-style capsule interior: Cancel button, centered 9-bar fluid equalizer,
 * and Stop button (under the user's thumb on whichever screen side the bubble sits).
 */
@Composable
private fun CompactListeningPill(
    active: Boolean,
    finishing: Boolean,
    stopFirst: Boolean,
    onCancel: () -> Unit,
    onStop: () -> Unit,
) {
    Row(
        Modifier.fillMaxSize(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (stopFirst) StopButton(finishing, onStop) else CancelButton(onCancel)
        VoiceEqualizer(
            active = active,
            finishing = finishing,
            modifier = Modifier
                .weight(1f)
                .height(22.dp)
                .padding(horizontal = 3.dp),
        )
        if (stopFirst) CancelButton(onCancel) else StopButton(finishing, onStop)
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
        Box(
            Modifier.size(28.dp).clip(CircleShape).background(SubtleBtn),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Close, "Cancel dictation", tint = Soft, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun StopButton(finishing: Boolean, onStop: () -> Unit) {
    Box(
        Modifier
            .size(BUBBLE_HEIGHT_DP.dp)
            .clip(CircleShape)
            .semantics {
                contentDescription = if (finishing) "Polishing what you said" else "Stop and type"
            }
            .clickable(enabled = !finishing, onClick = onStop),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(30.dp).clip(CircleShape).background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            if (finishing) {
                CircularProgressIndicator(color = Ink, strokeWidth = 2.dp, modifier = Modifier.size(15.dp))
            } else {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.5.dp)).background(Ink))
            }
        }
    }
}

/**
 * 9-bar symmetric, 60 fps fluid voice equalizer inspired by Wispr Flow & Murmur's 5-bar mark:
 * - While listening: symmetric bell-tapered bars react smoothly to real-time voice loudness with
 *   fast attack and liquid release, plus a gentle breathing idle pulse between words.
 * - While finishing: smoothly shifts into a calm travelling shimmer wave.
 */
@Composable
private fun VoiceEqualizer(
    active: Boolean,
    finishing: Boolean,
    modifier: Modifier,
) {
    val barCount = 9
    // Bell-shaped envelope so center bars rise tallest and edges taper gracefully.
    val envelope = remember { floatArrayOf(0.32f, 0.52f, 0.76f, 0.94f, 1.0f, 0.94f, 0.76f, 0.52f, 0.32f) }
    val heights = remember { FloatArray(barCount) { 0.16f } }
    var animSec by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        val startNanos = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val sec = (now - startNanos) / 1_000_000_000f
            val isFinishing = Murmur.state.value.phase == Phase.Finishing
            val levels = Murmur.state.value.levels
            val latest = levels.lastOrNull() ?: 0f

            for (i in 0 until barCount) {
                val target = if (isFinishing) {
                    // Calm travelling shimmer while cloud transcription & AI cleanup run.
                    val wave = (sin((sec * 6.5f - i * 0.65f).toDouble()).toFloat() + 1f) * 0.5f
                    (0.18f + 0.52f * wave) * (0.55f + 0.45f * envelope[i])
                } else {
                    // Energy ripples smoothly outward from the center bar, with organic harmonic variation.
                    val dist = abs(i - barCount / 2)
                    val sampleIdx = (levels.size - 1 - dist).coerceIn(0, maxOf(0, levels.size - 1))
                    val raw = if (levels.isNotEmpty()) (levels[sampleIdx] * 0.65f + latest * 0.35f) else 0f
                    val idleBreath = 0.14f + 0.08f * ((sin((sec * 3.2f + i * 0.75f).toDouble()).toFloat() + 1f) * 0.5f)
                    val harmonic = 0.74f + 0.26f * ((sin((sec * 11.5f + i * 1.45f).toDouble()).toFloat() + 1f) * 0.5f)
                    val voice = (raw * 1.15f).coerceIn(0f, 1f) * harmonic
                    (idleBreath + voice * 0.88f) * envelope[i]
                }.coerceIn(0.12f, 1f)

                val cur = heights[i]
                // Fast attack for crisp syllable response, smooth liquid decay.
                val k = if (target > cur) 0.36f else 0.14f
                heights[i] = cur + (target - cur) * k
            }
            animSec = sec
        }
    }

    Canvas(modifier) {
        // Read animSec inside draw scope so only the canvas invalidates at 60 fps.
        val sec = animSec
        val stroke = 2.4.dp.toPx()
        val usableW = (size.width - stroke).coerceAtLeast(1f)
        val step = usableW / (barCount - 1)
        val maxHalf = ((size.height - stroke) / 2f).coerceAtLeast(1f)

        for (i in 0 until barCount) {
            val h = heights[i].coerceIn(0.12f, 1f)
            val x = stroke / 2f + step * i
            val half = maxHalf * h
            val baseAlpha = if (finishing) {
                val shimmer = (sin((sec * 6.5f - i * 0.65f + PI / 4).toDouble()).toFloat() + 1f) * 0.5f
                0.38f + 0.58f * shimmer
            } else {
                (0.50f + 0.50f * h) * (0.72f + 0.28f * envelope[i])
            }
            drawLine(
                color = Color.White.copy(alpha = baseAlpha.coerceIn(0.35f, 1f)),
                start = Offset(x, size.height / 2f - half),
                end = Offset(x, size.height / 2f + half),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Scrolling level meter used in the in-app Try-it box. */
@Composable
fun Waveform(levels: () -> List<Float>, modifier: Modifier, color: Color = Color.White, bars: Int = 28) {
    Canvas(modifier) {
        val gap = size.width / bars
        val stroke = gap * 0.52f
        val shown = levels().takeLast(bars)
        val offset = bars - shown.size
        for (i in 0 until bars) {
            val level = if (i >= offset) shown[i - offset] else 0f
            val h = (size.height * (0.12f + 0.88f * level)).coerceAtMost(size.height)
            val x = gap * i + gap / 2
            val alpha = if (i >= offset) 0.92f else 0.22f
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
