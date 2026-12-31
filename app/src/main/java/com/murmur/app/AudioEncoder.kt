package com.murmur.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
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
 * - packs short clips as zero-overhead WAV and clips >4 s as compact 32 kbps AAC M4A (~8x smaller).
 *
 * Uses O(F) 128-bin histogram thresholding (zero sort allocations), single-pass multi-block
 * preparation (zero full-clip concat), direct little-endian WAV writes, and non-blocking pipelined
 * MediaCodec AAC encoding.
 */
object AudioEncoder {
    private const val FRAME_MS = 20
    private const val HEAD_PAD_MS = 200
    private const val TAIL_PAD_MS = 250
    private const val SPEECH_RMS_THRESHOLD = 0.0055f
    private const val MIN_PEAK_RMS = 0.012f
    private const val MIN_ACTIVE_FRAMES = 4
    private const val MIN_CONTIGUOUS_FRAMES = 3
    private const val NOISE_FLOOR_MULTIPLIER = 1.8f
    private const val MAX_ADAPTIVE_THRESHOLD = 0.020f
    // Lowered from 8 s -> 4 s and 48 kbps -> 32 kbps (~4 KB/s, matching doc comment):
    // cuts 4-8 s cellular uploads by 75-87% with zero ASR quality loss on 16 kHz mono speech.
    private const val M4A_THRESHOLD_SECONDS = 4
    private const val AAC_BITRATE = 32_000

    // Exact adaptive window for floor: threshold = clamp(floor * 1.8, 0.0055, 0.020).
    // Only floor values in [0.003055f, 0.011111f] change the clamped threshold.
    private const val HIST_BINS = 128
    private const val FLOOR_MIN = SPEECH_RMS_THRESHOLD / NOISE_FLOOR_MULTIPLIER
    private const val FLOOR_MAX = MAX_ADAPTIVE_THRESHOLD / NOISE_FLOOR_MULTIPLIER
    private const val HIST_SCALE = (HIST_BINS - 1) / (FLOOR_MAX - FLOOR_MIN)

    data class PreparedAudio(
        val samples: FloatArray,
        val peakRms: Float,
    )

    internal enum class NoiseProfile(val code: Int) {
        Unknown(0), Steady(1), LowContrast(2), Foreground(3)
    }

    internal data class SpeechBounds(
        val firstFrame: Int,
        val lastFrame: Int,
        val maxRms: Float,
        val hasSpeech: Boolean,
    )

    /**
     * Incremental 20 ms frame RMS tracker for O(1) live VAD and zero-rescan stop decisions.
     * Avoids rescanning all recorded PCM samples when the user stops speaking.
     */
    internal class IncrementalSpeechTracker(
        private val sampleRate: Int = SAMPLE_RATE,
        trackNoise: Boolean = false,
    ) {
        // Only Quick Dictate's worker needs the high-frequency envelope. Keep it off the mic thread.
        private var changes = if (trackNoise) FloatArray(128) else null
        private var previous = 0f
        private var changeEnergy = 0.0
        val frameSize = (sampleRate * FRAME_MS / 1000).coerceAtLeast(1)
        private var rms = FloatArray(128)
        private val hist = IntArray(HIST_BINS)
        private var count = 0
        private var maxRms = 0f
        var lastFrameRms: Float = 0f
            private set
        private var inFrame = 0
        private var sumSq = 0.0

        fun add(chunk: FloatArray) {
            var i = 0
            val n = chunk.size
            while (i < n) {
                val take = min(frameSize - inFrame, n - i)
                var sq = sumSq
                val end = i + take
                if (changes != null) {
                    var prev = previous
                    var energy = changeEnergy
                    for (j in i until end) {
                        val change = chunk[j] - prev
                        energy += change * change
                        prev = chunk[j]
                    }
                    changeEnergy = energy
                    previous = prev
                }
                while (i < end) {
                    val s = chunk[i]
                    sq += s * s
                    i++
                }
                sumSq = sq
                inFrame += take
                if (inFrame == frameSize) {
                    pushFrame(sqrt(sq / frameSize).toFloat())
                    inFrame = 0
                    sumSq = 0.0
                }
            }
        }

        private fun pushFrame(r: Float) {
            if (count == rms.size) rms = rms.copyOf(rms.size * 2)
            changes?.let {
                val levels = if (count == it.size) it.copyOf(rms.size).also { grown -> changes = grown } else it
                levels[count] = sqrt(changeEnergy / frameSize).toFloat()
                changeEnergy = 0.0
            }
            rms[count++] = r
            lastFrameRms = r
            if (r > maxRms) maxRms = r
            val bin = ((r - FLOOR_MIN) * HIST_SCALE).toInt().coerceIn(0, HIST_BINS - 1)
            hist[bin]++
        }

        /** Current adaptive silence threshold in O(128) — prevents ambient room hum from breaking VAD. */
        fun adaptiveThreshold(): Float {
            if (count < 10) return SPEECH_RMS_THRESHOLD
            val target = (count * 20) / 100
            var acc = 0
            for (b in 0 until HIST_BINS) {
                acc += hist[b]
                if (acc > target) {
                    if (b == 0) return SPEECH_RMS_THRESHOLD
                    if (b == HIST_BINS - 1) return MAX_ADAPTIVE_THRESHOLD
                    val floor = FLOOR_MIN + (b + 0.5f) / HIST_SCALE
                    return maxOf(SPEECH_RMS_THRESHOLD, minOf(floor * NOISE_FLOOR_MULTIPLIER, MAX_ADAPTIVE_THRESHOLD))
                }
            }
            return MAX_ADAPTIVE_THRESHOLD
        }

        /**
         * The trim threshold tops out at .020 RMS to protect continuous speech. A loud fan
         * can therefore pass every frame. Compare against the *uncapped* 20th percentile
         * in two bands. First differences preserve a soft word over low-frequency road noise.
         * Require a sustained rise so an isolated button click cannot qualify as a word.
         */
        fun noiseProfile(): NoiseProfile {
            val high = changes ?: return NoiseProfile.Unknown
            if (count < 20) return NoiseProfile.Unknown
            fun floor(values: FloatArray) = values.copyOf(count).apply { sort() }[count / 5]
            val base = floor(rms)
            if (base < FLOOR_MAX) return NoiseProfile.Unknown
            val highBase = floor(high).coerceAtLeast(0.0001f)
            val brightness = highBase / base
            var rise = 0
            var strong = 0
            var steady = true
            for (i in 0 until count) {
                val ratio = maxOf(rms[i] / base, high[i] / highBase)
                // A soft voiced syllable under loud hiss can change the spectral balance
                // even if the total level barely moves. Defer to the recognizer in doubt.
                val darker = brightness >= 0.85f && high[i] < rms[i] * brightness * 0.94f
                rise = if (ratio >= 1.12f || darker) rise + 1 else 0
                strong = if (ratio >= 2f) strong + 1 else 0
                if (strong >= MIN_CONTIGUOUS_FRAMES) return NoiseProfile.Foreground
                if (rise >= MIN_CONTIGUOUS_FRAMES) steady = false
            }
            // Mid-band tones can be sustained vowels. Give Live a chance to recognize them.
            return if (steady && (brightness >= 0.85f || brightness <= 0.065f)) NoiseProfile.Steady
                else NoiseProfile.LowContrast
        }

        fun bounds(): SpeechBounds {
            val totalFrames = if (inFrame > 0) count + 1 else count
            if (totalFrames == 0) return SpeechBounds(-1, -1, 0f, false)
            var peak = maxRms
            val tailRms = if (inFrame > 0) sqrt(sumSq / inFrame).toFloat().also { if (it > peak) peak = it } else -1f
            if (peak < MIN_PEAK_RMS) return SpeechBounds(-1, -1, peak, false)

            val threshold = if (totalFrames >= 10) {
                val target = (totalFrames * 20) / 100
                val tailBin = if (inFrame > 0) ((tailRms - FLOOR_MIN) * HIST_SCALE).toInt().coerceIn(0, HIST_BINS - 1) else -1
                var acc = 0
                var resolved = MAX_ADAPTIVE_THRESHOLD
                for (b in 0 until HIST_BINS) {
                    acc += hist[b] + if (b == tailBin) 1 else 0
                    if (acc > target) {
                        resolved = when (b) {
                            0 -> SPEECH_RMS_THRESHOLD
                            HIST_BINS - 1 -> MAX_ADAPTIVE_THRESHOLD
                            else -> {
                                val floor = FLOOR_MIN + (b + 0.5f) / HIST_SCALE
                                maxOf(SPEECH_RMS_THRESHOLD, minOf(floor * NOISE_FLOOR_MULTIPLIER, MAX_ADAPTIVE_THRESHOLD))
                            }
                        }
                        break
                    }
                }
                resolved
            } else {
                SPEECH_RMS_THRESHOLD
            }

            var firstSpeech = -1
            var lastSpeech = -1
            var activeFrames = 0
            var run = 0
            var maxRun = 0
            for (f in 0 until count) {
                if (rms[f] >= threshold) {
                    if (firstSpeech < 0) firstSpeech = f
                    lastSpeech = f
                    activeFrames++
                    run++
                    if (run > maxRun) maxRun = run
                } else {
                    run = 0
                }
            }
            if (inFrame > 0) {
                if (tailRms >= threshold) {
                    if (firstSpeech < 0) firstSpeech = count
                    lastSpeech = count
                    activeFrames++
                    run++
                    if (run > maxRun) maxRun = run
                }
            }
            val detected = firstSpeech >= 0 &&
                activeFrames >= MIN_ACTIVE_FRAMES &&
                maxRun >= MIN_CONTIGUOUS_FRAMES
            return SpeechBounds(firstSpeech, lastSpeech, peak, detected)
        }
    }

    private fun analyzeFrameRms(rmsValues: FloatArray, frameCount: Int = rmsValues.size): SpeechBounds {
        if (frameCount == 0) return SpeechBounds(-1, -1, 0f, false)
        var maxRms = 0f
        for (i in 0 until frameCount) {
            val r = rmsValues[i]
            if (r > maxRms) maxRms = r
        }
        if (maxRms < MIN_PEAK_RMS) return SpeechBounds(-1, -1, maxRms, false)

        // O(F) 128-bin histogram over the exact unclamped floor range (zero copyOf().sort()!).
        val threshold = if (frameCount >= 10) {
            val hist = IntArray(HIST_BINS)
            for (i in 0 until frameCount) {
                val bin = ((rmsValues[i] - FLOOR_MIN) * HIST_SCALE).toInt().coerceIn(0, HIST_BINS - 1)
                hist[bin]++
            }
            val target = (frameCount * 20) / 100
            var acc = 0
            var resolved = MAX_ADAPTIVE_THRESHOLD
            for (b in 0 until HIST_BINS) {
                acc += hist[b]
                if (acc > target) {
                    resolved = when (b) {
                        0 -> SPEECH_RMS_THRESHOLD
                        HIST_BINS - 1 -> MAX_ADAPTIVE_THRESHOLD
                        else -> {
                            val floor = FLOOR_MIN + (b + 0.5f) / HIST_SCALE
                            maxOf(SPEECH_RMS_THRESHOLD, minOf(floor * NOISE_FLOOR_MULTIPLIER, MAX_ADAPTIVE_THRESHOLD))
                        }
                    }
                    break
                }
            }
            resolved
        } else {
            SPEECH_RMS_THRESHOLD
        }

        var firstSpeech = -1
        var lastSpeech = -1
        var activeFrames = 0
        var run = 0
        var maxRun = 0
        for (f in 0 until frameCount) {
            if (rmsValues[f] >= threshold) {
                if (firstSpeech < 0) firstSpeech = f
                lastSpeech = f
                activeFrames++
                run++
                if (run > maxRun) maxRun = run
            } else {
                run = 0
            }
        }
        val detected = firstSpeech >= 0 &&
            activeFrames >= MIN_ACTIVE_FRAMES &&
            maxRun >= MIN_CONTIGUOUS_FRAMES
        return SpeechBounds(firstSpeech, lastSpeech, maxRms, detected)
    }

    /**
     * Fast zero-copy speech presence check over recorded PCM blocks.
     * Rejects pure silence, steady ambient hum, and brief hardware button clicks
     * without allocating or normalizing the full recording.
     */
    fun hasSpeech(chunks: List<FloatArray>, sampleRate: Int = SAMPLE_RATE): Boolean {
        var total = 0
        for (i in chunks.indices) total += chunks[i].size
        if (total == 0) return false
        val frameSize = (sampleRate * FRAME_MS / 1000).coerceAtLeast(1)
        val frameCount = (total + frameSize - 1) / frameSize
        val rmsValues = FloatArray(frameCount)
        var frameIdx = 0
        var inFrame = 0
        var sumSq = 0.0
        for (ci in chunks.indices) {
            val chunk = chunks[ci]
            var i = 0
            val n = chunk.size
            while (i < n) {
                val take = min(frameSize - inFrame, n - i)
                var sq = sumSq
                val end = i + take
                while (i < end) {
                    val s = chunk[i]
                    sq += s * s
                    i++
                }
                sumSq = sq
                inFrame += take
                if (inFrame == frameSize) {
                    rmsValues[frameIdx++] = sqrt(sq / frameSize).toFloat()
                    inFrame = 0
                    sumSq = 0.0
                }
            }
        }
        if (inFrame > 0 && frameIdx < frameCount) {
            rmsValues[frameIdx] = sqrt(sumSq / inFrame).toFloat()
        }
        return analyzeFrameRms(rmsValues, frameCount).hasSpeech
    }

    /**
     * Single-pass trim & normalize directly from chunked blocks using optional precomputed
     * [bounds] — eliminates full-recording concat allocation and redundant RMS passes.
     */
    internal fun prepareBlocks(
        chunks: List<FloatArray>,
        precomputedBounds: SpeechBounds? = null,
        sampleRate: Int = SAMPLE_RATE,
    ): PreparedAudio {
        var total = 0
        for (i in chunks.indices) total += chunks[i].size
        if (total == 0) return PreparedAudio(FloatArray(0), 0f)

        val frameSize = (sampleRate * FRAME_MS / 1000).coerceAtLeast(1)
        val bounds = precomputedBounds ?: run {
            val frameCount = (total + frameSize - 1) / frameSize
            val rmsValues = FloatArray(frameCount)
            var frameIdx = 0
            var inFrame = 0
            var sumSq = 0.0
            for (ci in chunks.indices) {
                val chunk = chunks[ci]
                var i = 0
                val n = chunk.size
                while (i < n) {
                    val take = min(frameSize - inFrame, n - i)
                    var sq = sumSq
                    val end = i + take
                    while (i < end) {
                        val s = chunk[i]
                        sq += s * s
                        i++
                    }
                    sumSq = sq
                    inFrame += take
                    if (inFrame == frameSize) {
                        rmsValues[frameIdx++] = sqrt(sq / frameSize).toFloat()
                        inFrame = 0
                        sumSq = 0.0
                    }
                }
            }
            if (inFrame > 0 && frameIdx < frameCount) {
                rmsValues[frameIdx] = sqrt(sumSq / inFrame).toFloat()
            }
            analyzeFrameRms(rmsValues, frameCount)
        }
        if (!bounds.hasSpeech) return PreparedAudio(FloatArray(0), bounds.maxRms)

        val headPad = sampleRate * HEAD_PAD_MS / 1000
        val tailPad = sampleRate * TAIL_PAD_MS / 1000
        val startSample = (bounds.firstFrame * frameSize - headPad).coerceAtLeast(0)
        val endSample = ((bounds.lastFrame + 1) * frameSize + tailPad).coerceAtMost(total)
        val sliceLen = (endSample - startSample).coerceAtLeast(0)
        if (sliceLen == 0) return PreparedAudio(FloatArray(0), bounds.maxRms)

        // Copy ONLY the trimmed [startSample, endSample) range and track peak in one pass!
        val slice = FloatArray(sliceLen)
        var dst = 0
        var offset = 0
        var peak = 0f
        for (ci in chunks.indices) {
            val chunk = chunks[ci]
            val cEnd = offset + chunk.size
            if (cEnd > startSample && offset < endSample) {
                val from = maxOf(0, startSample - offset)
                val to = minOf(chunk.size, endSample - offset)
                val len = to - from
                chunk.copyInto(slice, dst, from, to)
                var k = dst
                val kEnd = dst + len
                while (k < kEnd) {
                    val a = abs(slice[k])
                    if (a > peak) peak = a
                    k++
                }
                dst = kEnd
            }
            offset = cEnd
            if (offset >= endSample) break
        }
        normalizeInPlace(slice, peak)
        return PreparedAudio(slice, bounds.maxRms)
    }

    /**
     * Removes leading/trailing silence and gently normalizes quiet speech.
     * Returns empty samples when the clip contains no audible speech.
     */
    fun trimAndNormalize(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): PreparedAudio {
        if (samples.isEmpty()) return PreparedAudio(FloatArray(0), 0f)
        val frameSize = (sampleRate * FRAME_MS / 1000).coerceAtLeast(1)
        val frameCount = (samples.size + frameSize - 1) / frameSize
        val rmsValues = FloatArray(frameCount)

        for (f in 0 until frameCount) {
            val start = f * frameSize
            val end = min(start + frameSize, samples.size)
            var sumSq = 0.0
            var i = start
            while (i < end) {
                val s = samples[i]
                sumSq += s * s
                i++
            }
            rmsValues[f] = sqrt(sumSq / (end - start)).toFloat()
        }

        val bounds = analyzeFrameRms(rmsValues, frameCount)
        if (!bounds.hasSpeech) {
            return PreparedAudio(FloatArray(0), bounds.maxRms)
        }

        val headPad = sampleRate * HEAD_PAD_MS / 1000
        val tailPad = sampleRate * TAIL_PAD_MS / 1000
        val startSample = (bounds.firstFrame * frameSize - headPad).coerceAtLeast(0)
        val endSample = ((bounds.lastFrame + 1) * frameSize + tailPad).coerceAtMost(samples.size)
        val slice = samples.copyOfRange(startSample, endSample)

        var peak = 0f
        for (i in slice.indices) {
            val a = abs(slice[i])
            if (a > peak) peak = a
        }
        normalizeInPlace(slice, peak)
        return PreparedAudio(slice, bounds.maxRms)
    }

    private fun normalizeInPlace(slice: FloatArray, peak: Float) {
        if (peak in 0.015f..0.30f) {
            val gain = min(0.72f / peak, 4.5f)
            for (i in slice.indices) {
                val v = slice[i] * gain
                slice[i] = when {
                    v > 1f -> 1f
                    v < -1f -> -1f
                    else -> v
                }
            }
        }
    }

    /** Encodes trimmed PCM into the fastest compact upload format (WAV for <=4 s, M4A for >4 s). */
    fun encodeForUpload(
        ctx: Context,
        prepared: PreparedAudio,
        sampleRate: Int = SAMPLE_RATE,
    ): EncodedAudio = checkNotNull(encodeUnlessCancelled(ctx, prepared, sampleRate) { false })

    internal fun encodeUnlessCancelled(
        ctx: Context,
        prepared: PreparedAudio,
        sampleRate: Int = SAMPLE_RATE,
        cancelled: () -> Boolean,
    ): EncodedAudio? {
        if (cancelled()) return null
        val durationMs = prepared.samples.size * 1000L / sampleRate
        if (prepared.samples.size > sampleRate * M4A_THRESHOLD_SECONDS) {
            val m4a = runCatching { encodeAacM4a(ctx, prepared.samples, sampleRate, cancelled) }.getOrNull()
            if (cancelled()) return null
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

    private fun putIntLE(out: ByteArray, offset: Int, v: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        out[offset + 2] = ((v ushr 16) and 0xFF).toByte()
        out[offset + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun putShortLE(out: ByteArray, offset: Int, v: Int) {
        out[offset] = (v and 0xFF).toByte()
        out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    /** Packs float PCM (-1..1) into a standard 16-bit mono PCM WAV byte array (direct LE writes). */
    fun encodeWav(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val count = samples.size
        val dataBytes = count * 2
        val out = ByteArray(44 + dataBytes)

        out[0] = 'R'.code.toByte(); out[1] = 'I'.code.toByte(); out[2] = 'F'.code.toByte(); out[3] = 'F'.code.toByte()
        putIntLE(out, 4, 36 + dataBytes)
        out[8] = 'W'.code.toByte(); out[9] = 'A'.code.toByte(); out[10] = 'V'.code.toByte(); out[11] = 'E'.code.toByte()
        out[12] = 'f'.code.toByte(); out[13] = 'm'.code.toByte(); out[14] = 't'.code.toByte(); out[15] = ' '.code.toByte()
        putIntLE(out, 16, 16)
        putShortLE(out, 20, 1) // PCM
        putShortLE(out, 22, 1) // mono
        putIntLE(out, 24, sampleRate)
        putIntLE(out, 28, sampleRate * 2) // byte rate
        putShortLE(out, 32, 2) // block align
        putShortLE(out, 34, 16) // bits per sample
        out[36] = 'd'.code.toByte(); out[37] = 'a'.code.toByte(); out[38] = 't'.code.toByte(); out[39] = 'a'.code.toByte()
        putIntLE(out, 40, dataBytes)

        var dst = 44
        for (i in 0 until count) {
            val s = samples[i]
            val clamped = when {
                s > 1f -> 1f
                s < -1f -> -1f
                else -> s
            }
            val v = (clamped * 32767f).toInt()
            out[dst] = (v and 0xFF).toByte()
            out[dst + 1] = ((v ushr 8) and 0xFF).toByte()
            dst += 2
        }
        return out
    }

    /**
     * Hardware-accelerated AAC-LC encoding into an M4A container (~4 KB/sec at 32 kbps vs
     * 32 KB/sec for WAV). Streams float->PCM16 directly into codec input buffers with non-blocking
     * pipelined input/output drain loops (eliminating full-clip PCM copies and 10 ms poll stalls).
     */
    private fun encodeAacM4a(ctx: Context, samples: FloatArray, sampleRate: Int, cancelled: () -> Boolean): ByteArray? {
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

            val totalSamples = samples.size
            var samplePos = 0
            var inputDone = false
            var outputDone = false
            val rateLong = sampleRate.toLong()
            var scratch = ByteArray(16384)
            // Watchdog deadline prevents an OEM MediaCodec EOS quirk from ever wedging murmur-worker.
            val deadlineNs = System.nanoTime() + (totalSamples * 1_000_000_000L / rateLong).coerceIn(5_000_000_000L, 15_000_000_000L)

            while (!outputDone) {
                if (cancelled() || System.nanoTime() > deadlineNs) return null
                var progressed = false
                // Feed all immediately available input buffers without blocking.
                while (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    progressed = true
                    val inBuf = codec.getInputBuffer(inIdx)!!
                    inBuf.clear()
                    val remaining = totalSamples - samplePos
                    if (remaining <= 0) {
                        val ptsUs = samplePos * 1_000_000L / rateLong
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val capSamples = inBuf.capacity() / 2
                        val n = min(remaining, capSamples)
                        val byteLen = n * 2
                        if (scratch.size < byteLen) scratch = ByteArray(byteLen)
                        var dst = 0
                        val end = samplePos + n
                        var k = samplePos
                        while (k < end) {
                            val s = samples[k]
                            val clamped = when {
                                s > 1f -> 1f
                                s < -1f -> -1f
                                else -> s
                            }
                            val v = (clamped * 32767f).toInt()
                            scratch[dst] = (v and 0xFF).toByte()
                            scratch[dst + 1] = ((v ushr 8) and 0xFF).toByte()
                            dst += 2
                            k++
                        }
                        inBuf.order(ByteOrder.LITTLE_ENDIAN)
                        inBuf.put(scratch, 0, byteLen)
                        val ptsUs = samplePos * 1_000_000L / rateLong
                        samplePos = end
                        codec.queueInputBuffer(inIdx, 0, byteLen, ptsUs, 0)
                    }
                }

                // Drain all ready outputs; only sleep 2 ms if BOTH input and output stalled.
                while (!outputDone) {
                    val waitUs = if (progressed) 0L else 2_000L
                    val outIdx = codec.dequeueOutputBuffer(info, waitUs)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                            progressed = true
                        }
                        outIdx >= 0 -> {
                            progressed = true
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
                        else -> break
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

            // Single exact-size read (eliminates 32-byte ByteArrayOutputStream resize churn).
            return tmp.readBytes()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            tmp.delete()
        }
    }
}
