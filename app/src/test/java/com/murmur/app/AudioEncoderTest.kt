package com.murmur.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sin

class AudioEncoderTest {

    private fun sineWave(seconds: Float, amp: Float = 0.4f, freqHz: Float = 440f): FloatArray {
        val n = (SAMPLE_RATE * seconds).toInt()
        return FloatArray(n) { i -> (sin(2.0 * Math.PI * freqHz * i / SAMPLE_RATE) * amp).toFloat() }
    }

    @Test
    fun pureSilenceReturnsEmpty() {
        val silence = FloatArray(SAMPLE_RATE * 2) { 0.0005f }
        val prepared = AudioEncoder.trimAndNormalize(silence)
        assertEquals(0, prepared.samples.size)
    }

    @Test
    fun trimsLeadingAndTrailingSilenceWithPadding() {
        val leadSilence = FloatArray(SAMPLE_RATE * 2) // 2 s silence
        val speech = sineWave(1.0f, amp = 0.5f)
        val tailSilence = FloatArray(SAMPLE_RATE * 2) // 2 s silence
        val full = leadSilence + speech + tailSilence

        val prepared = AudioEncoder.trimAndNormalize(full)
        // Original 5 s -> trimmed ~1.45 s (1 s speech + 0.2 s head + 0.25 s tail).
        assertTrue("Expected trimmed length < 1.8 s, got ${prepared.samples.size}", prepared.samples.size < (SAMPLE_RATE * 1.8f).toInt())
        assertTrue("Expected trimmed length > 1.2 s, got ${prepared.samples.size}", prepared.samples.size > (SAMPLE_RATE * 1.2f).toInt())
    }

    @Test
    fun boostsQuietSpeechWithoutClipping() {
        val quiet = sineWave(1.0f, amp = 0.06f)
        val prepared = AudioEncoder.trimAndNormalize(quiet)
        val peak = prepared.samples.maxOf { abs(it) }
        assertTrue("Expected quiet audio boosted above 0.20, got $peak", peak > 0.20f)
        assertTrue("Expected no clipping (<= 1.0), got $peak", peak <= 1.0f)
    }

    @Test
    fun rejectsButtonClicksAndSteadyAmbientHum() {
        // Mechanical side-button clicks at start & end (40 ms each) separated by 2 s silence.
        val click = sineWave(0.04f, amp = 0.08f)
        val quiet = FloatArray(SAMPLE_RATE * 2) { 0.001f }
        val clickOnly = click + quiet + click
        val chunks = clickOnly.toList().chunked(800).map { it.toFloatArray() }
        assertEquals(false, AudioEncoder.hasSpeech(chunks))
        assertEquals(0, AudioEncoder.trimAndNormalize(clickOnly).samples.size)

        // Steady room/fan hum (~0.015 RMS flat) for 3 s without vocal modulation.
        val hum = sineWave(3.0f, amp = 0.020f, freqHz = 120f)
        val humChunks = hum.toList().chunked(800).map { it.toFloatArray() }
        assertEquals(false, AudioEncoder.hasSpeech(humChunks))
        assertEquals(0, AudioEncoder.trimAndNormalize(hum).samples.size)
    }

    @Test
    fun acceptsSoftShortSpeechAndContinuousSpeech() {
        val room = FloatArray(SAMPLE_RATE) { 0.002f }
        val softWord = sineWave(0.25f, amp = 0.025f)
        val clip = room + softWord + room
        val chunks = clip.toList().chunked(800).map { it.toFloatArray() }
        assertTrue(AudioEncoder.hasSpeech(chunks))
        assertTrue(AudioEncoder.trimAndNormalize(clip).samples.isNotEmpty())

        // Short nonstop speech with zero leading/trailing silence.
        val continuous = sineWave(0.5f, amp = 0.25f)
        assertTrue(AudioEncoder.hasSpeech(listOf(continuous)))
        assertTrue(AudioEncoder.trimAndNormalize(continuous).samples.isNotEmpty())
    }

    @Test
    fun wavHeaderAndPcmSamplesAreValid() {
        val samples = floatArrayOf(0f, 0.5f, -0.5f, 1.0f, -1.0f)
        val wav = AudioEncoder.encodeWav(samples, SAMPLE_RATE)
        assertEquals(44 + samples.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, buf.getShort(20).toInt()) // PCM
        assertEquals(1, buf.getShort(22).toInt()) // mono
        assertEquals(SAMPLE_RATE, buf.getInt(24))
        assertEquals(16, buf.getShort(34).toInt()) // 16-bit
        assertEquals(samples.size * 2, buf.getInt(40))
        assertEquals(0, buf.getShort(44).toInt())
        assertTrue(buf.getShort(46).toInt() > 16000)
        assertTrue(buf.getShort(48).toInt() < -16000)
    }
}
