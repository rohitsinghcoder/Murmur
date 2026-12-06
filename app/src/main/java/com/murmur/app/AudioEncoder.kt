package com.murmur.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/** Encoded audio ready to upload to a cloud speech-to-text endpoint. */
data class EncodedAudio(
    val bytes: ByteArray,
    val fileName: String,
    val mimeType: String,
    val durationMs: Long,
    val peakRms: Float,
)

/**
 * Prepares recorded 16 kHz mono float PCM for fast, accurate cloud transcription:
 * - trims dead silence from the edges (reduces upload size and prevents Whisper hallucinations),
 * - gently boosts quiet speech so distant or soft voice is still heard clearly,
 * - packs short clips as zero-overhead WAV and long clips (>8 s) as compact AAC M4A (~8x smaller).
 */
object AudioEncoder {
    private const val FRAME_MS = 20
    private const val HEAD_PAD_MS = 200
    private const val TAIL_PAD_MS = 250
    private const val SPEECH_RMS_THRESHOLD = 0.0055f
    private const val MIN_PEAK_RMS = 0.008f
    private const val M4A_THRESHOLD_SECONDS = 8
    private const val AAC_BITRATE = 32_000

    data class PreparedAudio(
        val samples: FloatArray,
        val peakRms: Float,
    )

    /**
     * Removes leading/trailing silence and gently normalizes quiet speech.
     * Returns empty samples when the clip contains no audible speech.
     */
    fun trimAndNormalize(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): PreparedAudio {
        if (samples.isEmpty()) return PreparedAudio(FloatArray(0), 0f)
        val frameSize = (sampleRate * FRAME_MS / 1000).coerceAtLeast(1)
        val frameCount = (samples.size + frameSize - 1) / frameSize

        var firstSpeech = -1
        var lastSpeech = -1
        var maxRms = 0f

        for (f in 0 until frameCount) {
            val start = f * frameSize
            val end = min(start + frameSize, samples.size)
            var sumSq = 0.0
            for (i in start until end) {
                val s = samples[i]
                sumSq += s * s
            }
            val rms = sqrt(sumSq / (end - start)).toFloat()
            if (rms > maxRms) maxRms = rms
            if (rms >= SPEECH_RMS_THRESHOLD) {
                if (firstSpeech < 0) firstSpeech = f
                lastSpeech = f
            }
        }

        if (firstSpeech < 0 || maxRms < MIN_PEAK_RMS) {
            return PreparedAudio(FloatArray(0), maxRms)
        }

        val headPad = sampleRate * HEAD_PAD_MS / 1000
        val tailPad = sampleRate * TAIL_PAD_MS / 1000
        val startSample = (firstSpeech * frameSize - headPad).coerceAtLeast(0)
        val endSample = ((lastSpeech + 1) * frameSize + tailPad).coerceAtMost(samples.size)
        val slice = samples.copyOfRange(startSample, endSample)

        // Gently boost quiet/distant recordings without amplifying pure background hiss.
        var peak = 0f
        for (s in slice) {
            val a = abs(s)
            if (a > peak) peak = a
        }
        if (peak in 0.015f..0.30f) {
            val gain = min(0.72f / peak, 4.5f)
            for (i in slice.indices) {
                slice[i] = (slice[i] * gain).coerceIn(-1f, 1f)
            }
        }

        return PreparedAudio(slice, maxRms)
    }

    /** Encodes trimmed PCM into the fastest compact upload format (WAV for short, M4A for long). */
    fun encodeForUpload(
        ctx: Context,
        prepared: PreparedAudio,
        sampleRate: Int = SAMPLE_RATE,
    ): EncodedAudio {
        val durationMs = prepared.samples.size * 1000L / sampleRate
        if (prepared.samples.size > sampleRate * M4A_THRESHOLD_SECONDS) {
            val m4a = runCatching { encodeAacM4a(ctx, prepared.samples, sampleRate) }.getOrNull()
            if (m4a != null && m4a.isNotEmpty()) {
                return EncodedAudio(
                    bytes = m4a,
                    fileName = "audio.m4a",
                    mimeType = "audio/mp4",
                    durationMs = durationMs,
                    peakRms = prepared.peakRms,
                )
            }
        }
        return EncodedAudio(
            bytes = encodeWav(prepared.samples, sampleRate),
            fileName = "audio.wav",
            mimeType = "audio/wav",
            durationMs = durationMs,
            peakRms = prepared.peakRms,
        )
    }

    /** Packs float PCM (-1..1) into a standard 16-bit mono PCM WAV byte array. */
    fun encodeWav(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val dataBytes = samples.size * 2
        val totalBytes = 44 + dataBytes
        val out = ByteArray(totalBytes)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        buf.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        buf.putInt(36 + dataBytes)
        buf.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        buf.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        buf.putInt(16) // PCM chunk size
        buf.putShort(1) // PCM format
        buf.putShort(1) // mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2) // byte rate
        buf.putShort(2) // block align
        buf.putShort(16) // bits per sample
        buf.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        buf.putInt(dataBytes)

        for (s in samples) {
            val clamped = s.coerceIn(-1f, 1f)
            val v = (clamped * 32767f).toInt().coerceIn(-32768, 32767)
            buf.putShort(v.toShort())
        }
        return out
    }

    /**
     * Hardware-accelerated AAC-LC encoding into an M4A container (~4 KB/sec at 32 kbps vs
     * 32 KB/sec for WAV). Falls back to WAV on any codec quirk.
     */
    private fun encodeAacM4a(ctx: Context, samples: FloatArray, sampleRate: Int): ByteArray? {
        val tmp = File.createTempFile("murmur-aac-", ".m4a", ctx.cacheDir)
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            val info = MediaCodec.BufferInfo()

            // Convert float PCM to little-endian 16-bit PCM bytes once.
            val pcm = ByteArray(samples.size * 2)
            val pcmBuf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) {
                val v = (s.coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767)
                pcmBuf.putShort(v.toShort())
            }

            var inputOffset = 0
            var inputDone = false
            var outputDone = false
            val bytesPerSec = sampleRate * 2L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val remaining = pcm.size - inputOffset
                        if (remaining <= 0) {
                            val ptsUs = inputOffset * 1_000_000L / bytesPerSec
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val toWrite = min(remaining, inBuf.capacity())
                            // Keep 2-byte sample alignment.
                            val aligned = toWrite and 1.inv()
                            val ptsUs = inputOffset * 1_000_000L / bytesPerSec
                            inBuf.put(pcm, inputOffset, aligned)
                            inputOffset += aligned
                            codec.queueInputBuffer(inIdx, 0, aligned, ptsUs, 0)
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && info.size > 0 && muxerStarted) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, outBuf, info)
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outIdx, false)
                        if (eos) outputDone = true
                    }
                }
            }

            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null
            codec.stop()
            codec.release()
            codec = null

            val out = ByteArrayOutputStream()
            tmp.inputStream().use { it.copyTo(out) }
            return out.toByteArray()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            tmp.delete()
        }
    }
}
