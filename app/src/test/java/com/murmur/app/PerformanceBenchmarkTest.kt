package com.murmur.app

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class PerformanceBenchmarkTest {

    private fun measureUs(warmup: Int, runs: Int, block: () -> Unit): Double {
        repeat(warmup) { block() }
        val times = LongArray(runs)
        for (i in 0 until runs) {
            val t0 = System.nanoTime()
            block()
            times[i] = System.nanoTime() - t0
        }
        times.sort()
        return times[runs / 2] / 1_000.0
    }

    @Test
    fun benchmarkHotPaths() {
        // 1. PersonalMemory full dictionary (300 corrections + 400 vocab)
        val snap = MemorySnapshot(
            vocab = (1..400).map { i ->
                VocabEntry(
                    word = when (i % 4) {
                        0 -> "GitHub$i"
                        1 -> "OnePlus$i"
                        2 -> "ADB$i"
                        else -> "CustomTerm$i"
                    },
                    hits = (i % 15) + 1,
                    addedAt = 1_700_000_000_000L + i,
                )
            },
            corrections = (1..300).map { i ->
                CorrectionRule(
                    wrong = if (i == 1) "wisper flow" else "misheardword$i",
                    right = if (i == 1) "Wispr Flow" else "CorrectedTerm$i",
                    hits = (i % 10) + 1,
                    addedAt = 1_700_000_000_000L + i,
                )
            },
        )
        val memCleanText =
            "Please send the quarterly performance review to the engineering team before Friday afternoon so everyone can review the notes."
        val memMatchText =
            "Using wisper flow on oneplus2 with github4 and adb3 while testing misheardword120 and customterm99."

        val memCleanUs = measureUs(5, 25) {
            PersonalMemory.applyDeterministic(memCleanText, snap)
        }
        val memMatchUs = measureUs(5, 25) {
            PersonalMemory.applyDeterministic(memMatchText, snap)
        }
        val whisperPromptUs = measureUs(10, 100) {
            PersonalMemory.buildWhisperPrompt(snap, "and then we deploy it to production")
        }
        val llmCtxUs = measureUs(10, 100) {
            PersonalMemory.buildLlmMemoryContext(snap)
        }

        // 2. PersonalMemory.extractLearnings (1-word edit in 140-word transcript)
        val baseWords = (1..140).map { i -> if (i == 70) "githib" else "word$i" }
        val origLong = baseWords.joinToString(" ")
        val editLong = baseWords.mapIndexed { idx, w -> if (idx == 69) "GitHub" else w }.joinToString(" ")
        val extractUs = measureUs(10, 100) {
            PersonalMemory.extractLearnings(origLong, editLong)
        }

        // 3. Cleanup.tidy (clean prose vs filler+number heavy prose)
        val cleanProse = List(20) {
            "The new architecture keeps latency low while preserving strict privacy across every screen and keyboard."
        }.joinToString(" ")
        val messyProse = List(20) {
            "Um, i think, uh, we need twenty five dollars at three thirty pm and the the report is fifty percent done."
        }.joinToString(" ")

        val tidyCleanUs = measureUs(20, 100) { Cleanup.tidy(cleanProse) }
        val tidyMessyUs = measureUs(20, 100) { Cleanup.tidy(messyProse) }
        val numbersCleanUs = measureUs(20, 100) { Numbers.format(cleanProse) }
        val numbersRichUs = measureUs(20, 100) { Numbers.format(messyProse) }

        // 4. AudioEncoder (10 s clip: 1 s silence + 8 s speech + 1 s silence)
        val lead = FloatArray(SAMPLE_RATE) { 0.001f }
        val speech = FloatArray(SAMPLE_RATE * 8) { i ->
            (sin(2.0 * Math.PI * 440.0 * i / SAMPLE_RATE) * 0.25).toFloat()
        }
        val tail = FloatArray(SAMPLE_RATE) { 0.001f }
        val full = lead + speech + tail
        val blocks = (0 until full.size step 800).map { i ->
            full.copyOfRange(i, minOf(i + 800, full.size))
        }
        val hasSpeechUs = measureUs(10, 50) { AudioEncoder.hasSpeech(blocks) }
        val trimUs = measureUs(10, 50) { AudioEncoder.trimAndNormalize(full) }
        val wavUs = measureUs(10, 50) { AudioEncoder.encodeWav(speech) }

        // 5. VoiceWave 120 frames (1 second @ 120 Hz) — LUT path used by VoiceWaveView.onDraw
        var sink = 0f
        val waveUs = measureUs(10, 50) {
            var acc = 0f
            for (frame in 0 until 120) {
                val ph = frame * 0.05f
                for (layer in 2 downTo 0) {
                    val amp = VoiceWave.amplitude(0.6f, ph, layer)
                    val base = VoiceWave.BASE_SHAPE[layer]
                    for (i in 1..VoiceWave.STEPS) {
                        acc += base[i] * amp
                    }
                }
            }
            sink = acc
        }

        println("BENCH_MEMORY_CLEAN_US=${"%.1f".format(memCleanUs)}")
        println("BENCH_MEMORY_MATCH_US=${"%.1f".format(memMatchUs)}")
        println("BENCH_WHISPER_PROMPT_US=${"%.1f".format(whisperPromptUs)}")
        println("BENCH_LLM_CONTEXT_US=${"%.1f".format(llmCtxUs)}")
        println("BENCH_EXTRACT_LEARNINGS_US=${"%.1f".format(extractUs)}")
        println("BENCH_TIDY_CLEAN_US=${"%.1f".format(tidyCleanUs)}")
        println("BENCH_TIDY_MESSY_US=${"%.1f".format(tidyMessyUs)}")
        println("BENCH_NUMBERS_CLEAN_US=${"%.1f".format(numbersCleanUs)}")
        println("BENCH_NUMBERS_RICH_US=${"%.1f".format(numbersRichUs)}")
        println("BENCH_AUDIO_HAS_SPEECH_US=${"%.1f".format(hasSpeechUs)}")
        println("BENCH_AUDIO_TRIM_US=${"%.1f".format(trimUs)}")
        println("BENCH_AUDIO_WAV_US=${"%.1f".format(wavUs)}")
        println("BENCH_VOICE_WAVE_120F_US=${"%.1f".format(waveUs)} sink=$sink")
        assertTrue(memCleanUs >= 0.0)
    }
}
