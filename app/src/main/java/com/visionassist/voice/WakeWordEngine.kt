package com.visionassist.voice

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Grammar operating mode for the offline wake-word engine (TECH_SPEC Item 3).
 */
enum class WakeWordListeningMode {
    /** Passive activation grammar: `["hey vision", "[unk]"]`. */
    WAKE_WORD,

    /** Active-session interruption grammar: `["stop navigation", "cancel", "retry", "repeat", "[unk]"]`. */
    ACTIVE_SESSION
}

/**
 * Events emitted by [WakeWordEngine] when a grammar-constrained phrase matches.
 */
sealed class WakeWordEvent {
    data class WakeWordDetected(val phrase: String) : WakeWordEvent()
    data class SessionCommandDetected(val command: String) : WakeWordEvent()
    data class Error(val message: String, val cause: Throwable? = null) : WakeWordEvent()
}

/**
 * Isolated offline wake-word engine interface supporting strict microphone release on pause
 * so half-duplex TTS playback and Android [android.speech.SpeechRecognizer] never collide
 * on `AudioRecord` (TECH_SPEC Item 3).
 */
interface WakeWordEngine {
    val events: SharedFlow<WakeWordEvent>
    val isListening: StateFlow<Boolean>
    val isModelLoaded: StateFlow<Boolean>
    val activeMode: StateFlow<WakeWordListeningMode>

    /** Loads the bundled offline acoustic model into transient runtime memory. */
    suspend fun initialize(): Boolean

    /** Starts microphone capture using the requested [mode] grammar. */
    suspend fun startListening(mode: WakeWordListeningMode = WakeWordListeningMode.WAKE_WORD)

    /**
     * Strictly stops and releases the microphone (`AudioRecord`) while retaining the loaded
     * acoustic model in memory for instant resume.
     */
    suspend fun pauseListening()

    /** Re-acquires the microphone and resumes listening in the current [activeMode]. */
    suspend fun resumeListening()

    /** Switches between wake-word and active-session grammars cleanly. */
    suspend fun switchMode(mode: WakeWordListeningMode)

    /** Releases microphone, recognizer, and loaded model from memory. */
    fun release()
}
