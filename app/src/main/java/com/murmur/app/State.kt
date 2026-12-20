package com.murmur.app

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlin.math.sqrt

enum class Phase {
    Off, Loading, Ready,

    /** The model is in use by the speed test; dictation waits until it's done. */
    Busy,
    Listening, Finishing;

    /** A dictation is in progress. */
    val isActive get() = this == Listening || this == Finishing
}

@Immutable
data class DictationState(
    val phase: Phase = Phase.Off,
    /** Live transcript of the current dictation. */
    val partial: String = "",
    /** Short status hint shown in the pill when partial is empty or while finishing. */
    val statusHint: String = "",
    /** ElapsedRealtime timestamp when the current listening session began. */
    val recordingStartedAt: Long? = null,
    /** Optional preview-only waveform samples; live recording emits via [Murmur.audioLevel] instead. */
    val levels: List<Float> = emptyList(),
    val error: String? = null,
    val loadMs: Long? = null,
    /** Where the loaded offline model runs. */
    val backend: Backend? = null,
    /** Human-readable engine label of the last dictation (e.g. "Cloud · Whisper v3 + Smart"). */
    val lastSource: String? = null,
    /** Uncleaned raw STT output of the last dictation (for inspection / debugging). */
    val lastRawText: String? = null,
    val lastAudioMs: Long? = null,
    /** Time from tapping stop to having the final text. */
    val lastLatencyMs: Long? = null,
    /** True while dictating a voice-edit instruction over highlighted text. */
    val isVoiceEdit: Boolean = false,
    /** Audio duration (ms) of a saved failed dictation available for 1-tap retry, or null. */
    val pendingRetryAudioMs: Long? = null,
)

/** App-wide dictation state shared by the service, the voice keyboard and the main screen. */
object Murmur {
    private val _state = MutableStateFlow(DictationState())
    val state: StateFlow<DictationState> = _state

    /**
     * High-frequency microphone level channel (0..1), decoupled from [state] so audio metering
     * never causes whole-screen Compose recompositions or wakes detached Live Alert observers.
     */
    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel

    /**
     * Fixed 50 ms cadence meter ticks for scrolling history bars ([QuickPill]). Unlike [StateFlow],
     * [SharedFlow] delivers consecutive equal values (e.g. steady silence) so the 9-bar history
     * keeps advancing while still doing zero work when no collector is subscribed.
     */
    private val _meterTicks = MutableSharedFlow<Float>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val meterTicks: SharedFlow<Float> = _meterTicks.asSharedFlow()

    val hasAudioLevelCollectors: Boolean
        get() = _audioLevel.subscriptionCount.value > 0

    val hasMeterCollectors: Boolean
        get() = _meterTicks.subscriptionCount.value > 0

    fun update(change: (DictationState) -> DictationState) = _state.update(change)

    /** Zero-allocation level update; completely skipped when no waveform UI is observing. */
    fun emitAudioLevel(level: Float) {
        if (_audioLevel.subscriptionCount.value > 0) {
            _audioLevel.value = level
        }
    }

    /** Emits one 50 ms meter history sample when a pill meter is observing. */
    fun emitMeterTick(level: Float) {
        if (_meterTicks.subscriptionCount.value > 0) {
            _meterTicks.tryEmit(level)
        }
    }

    fun resetAudioLevel() {
        if (_audioLevel.value != 0f) _audioLevel.value = 0f
    }
}

/**
 * Aggregates arbitrary mic read sizes (e.g. 20 ms = 320 samples) into exact 50 ms (800-sample)
 * RMS windows so [QuickPill]'s 9-bar meter keeps its original 450 ms history semantics.
 */
internal class MeterWindow(private val windowSamples: Int = SAMPLE_RATE / 20) {
    private var sumSq = 0.0
    private var count = 0

    fun add(samples: FloatArray, onWindowRms: (Float) -> Unit) {
        var i = 0
        val n = samples.size
        while (i < n) {
            val need = windowSamples - count
            val take = minOf(need, n - i)
            val end = i + take
            while (i < end) {
                val s = samples[i].toDouble()
                sumSq += s * s
                i++
            }
            count += take
            if (count == windowSamples) {
                onWindowRms(sqrt(sumSq / windowSamples).toFloat())
                sumSq = 0.0
                count = 0
            }
        }
    }

    fun reset() {
        sumSq = 0.0
        count = 0
    }
}
