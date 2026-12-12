package com.murmur.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.*

/** Keep each crest in place. Loudness changes the height, never the width. */
internal object VoiceWave {
    fun smooth(current: Float, target: Float, seconds: Float): Float {
        val tau = if (target > current) .115f else .31f
        return current + (target.coerceIn(0f, 1f) - current) * (1f - exp(-seconds / tau))
    }

    fun height(x: Float, level: Float, phase: Float, layer: Int): Float {
        val envelope = (1f - x * x).coerceAtLeast(0f).pow(2)
        val ripple = sin(phase + layer * 1.5f) * .105f * level
        val carrier = cos(x * (11f + layer * 2f))
        val amplitude = (.14f + .66f * level + ripple) * (1f - layer * .18f)
        return envelope * carrier * amplitude * if (layer == 1) -1f else 1f
    }
}

internal class VoiceWaveView(context: Context) : View(context) {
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

    fun update(active: Boolean, sample: Float) {
        if (active != listening) {
            listening = active
            animate = ValueAnimator.areAnimatorsEnabled()
            lastFrame = 0L
        }
        target = if (active) sample else 0f
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val now = drawingTime
        val elapsed = if (lastFrame == 0L) .016f else ((now - lastFrame) / 1000f).coerceIn(0f, .05f)
        lastFrame = now
        level = if (animate) VoiceWave.smooth(level, target, elapsed) else if (listening) .45f else 0f
        if (animate && listening) phase = (phase + elapsed * 3.1f) % (2f * PI.toFloat())
        val density = resources.displayMetrics.density
        val inset = 2f * density
        val center = height / 2f
        for (layer in 2 downTo 0) {
            paint.color = waveColor
            paint.alpha = when (layer) { 0 -> 255; 1 -> 110; else -> 64 }
            paint.strokeWidth = density * (if (layer == 0) 2.2f else 1.4f)
            curve.rewind()
            curve.moveTo(inset, center)
            for (i in 1..144) {
                val u = i / 144f
                val y = VoiceWave.height(u * 2 - 1, level, phase, layer)
                curve.lineTo(inset + u * (width - 2 * inset), center - y * (center - inset))
            }
            canvas.drawPath(curve, paint)
        }
        if (animate && (listening || level > .002f)) postInvalidateOnAnimation()
    }

    var waveColor: Int = 0xFFFF885F.toInt()
}
