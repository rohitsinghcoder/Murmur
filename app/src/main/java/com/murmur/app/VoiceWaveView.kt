package com.murmur.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** Keep each crest in place. Loudness changes the height, never the width. */
internal object VoiceWave {
    internal const val STEPS = 144

    /** Static LUT of `envelope(x) * cos(x * (11 + 2 * layer)) * sign(layer)` across all 3 layers. */
    internal val BASE_SHAPE: Array<FloatArray> = Array(3) { layer ->
        val freq = 11f + layer * 2f
        val sign = if (layer == 1) -1f else 1f
        FloatArray(STEPS + 1) { i ->
            val x = (i / STEPS.toFloat()) * 2f - 1f
            val e = (1f - x * x).coerceAtLeast(0f)
            (e * e) * cos(x * freq) * sign
        }
    }

    fun smooth(current: Float, target: Float, seconds: Float): Float {
        val tau = if (target > current) .115f else .31f
        return current + (target.coerceIn(0f, 1f) - current) * (1f - exp(-seconds / tau))
    }

    fun amplitude(level: Float, phase: Float, layer: Int): Float {
        val ripple = sin(phase + layer * 1.5f) * .105f * level
        return (.14f + .66f * level + ripple) * (1f - layer * .18f)
    }

    fun height(x: Float, level: Float, phase: Float, layer: Int): Float {
        val e = (1f - x * x).coerceAtLeast(0f)
        val carrier = cos(x * (11f + layer * 2f))
        return (e * e) * carrier * amplitude(level, phase, layer) * if (layer == 1) -1f else 1f
    }
}

internal class VoiceWaveView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val inset = 2f * density
    private val strokeWidths = floatArrayOf(density * 2.2f, density * 1.4f, density * 1.4f)
    private val xs = FloatArray(VoiceWave.STEPS + 1)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val curve = Path()
    private var target = 0f
    private var level = 0f
    private var phase = 0f
    private var lastFrame = 0L
    private var listening = false
    private var animate = true

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val span = (w - 2f * inset).coerceAtLeast(0f)
        val invSteps = 1f / VoiceWave.STEPS
        for (i in 0..VoiceWave.STEPS) {
            xs[i] = inset + (i * invSteps) * span
        }
    }

    fun update(active: Boolean, sample: Float) {
        val nextTarget = if (active) sample else 0f
        if (!active && !listening && level <= .002f && target == 0f && nextTarget == 0f) return
        if (active != listening) {
            listening = active
            animate = ValueAnimator.areAnimatorsEnabled()
            lastFrame = 0L
        }
        target = nextTarget
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val now = drawingTime
        val elapsed = if (lastFrame == 0L) .016f else ((now - lastFrame) / 1000f).coerceIn(0f, .05f)
        lastFrame = now
        level = if (animate) VoiceWave.smooth(level, target, elapsed) else if (listening) .45f else 0f
        if (animate && listening) phase = (phase + elapsed * 3.1f) % (2f * PI.toFloat())
        val center = height / 2f
        val halfSpan = center - inset
        for (layer in 2 downTo 0) {
            paint.color = waveColor
            paint.alpha = when (layer) { 0 -> 255; 1 -> 110; else -> 64 }
            paint.strokeWidth = strokeWidths[layer]
            val scale = VoiceWave.amplitude(level, phase, layer) * halfSpan
            val base = VoiceWave.BASE_SHAPE[layer]
            curve.rewind()
            curve.moveTo(inset, center)
            for (i in 1..VoiceWave.STEPS) {
                curve.lineTo(xs[i], center - base[i] * scale)
            }
            canvas.drawPath(curve, paint)
        }
        if (animate && (listening || level > .002f)) postInvalidateOnAnimation()
    }

    var waveColor: Int = 0xFFFF885F.toInt()
}
