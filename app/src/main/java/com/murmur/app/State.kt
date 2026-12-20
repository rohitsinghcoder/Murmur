package com.murmur.app

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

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

    val hasAudioLevelCollectors: Boolean
        get() = _audioLevel.subscriptionCount.value > 0

    fun update(change: (DictationState) -> DictationState) = _state.update(change)

    /** Zero-allocation level update; completely skipped when no waveform UI is observing. */
    fun emitAudioLevel(level: Float) {
        if (_audioLevel.subscriptionCount.value > 0) {
            _audioLevel.value = level
        }
    }

    fun resetAudioLevel() {
        if (_audioLevel.value != 0f) _audioLevel.value = 0f
    }
}
