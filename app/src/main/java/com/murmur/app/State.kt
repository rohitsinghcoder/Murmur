package com.murmur.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class Phase {
    Off, Loading, Ready,

    /** The model is in use by the speed test; dictation waits until it's done. */
    Busy,
    Listening, Finishing;

    /** A dictation is in progress (the bubble shows the wide pill). */
    val isActive get() = this == Listening || this == Finishing
}

data class DictationState(
    val phase: Phase = Phase.Off,
    /** Live transcript of the current dictation. */
    val partial: String = "",
    /** Short status hint shown in the pill when partial is empty or while finishing. */
    val statusHint: String = "",
    /** ElapsedRealtime timestamp when the current listening session began. */
    val recordingStartedAt: Long? = null,
    /** Recent microphone levels (0..1), newest last, for the waveform. */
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

/** App-wide dictation state shared by the service, the bubble and the main screen. */
object Murmur {
    private val _state = MutableStateFlow(DictationState())
    val state: StateFlow<DictationState> = _state

    fun update(change: (DictationState) -> DictationState) = _state.update(change)
}
