package com.visionassist.audio

import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Queueing strategy for TTS dispatch matching Android TextToSpeech queue semantics.
 */
enum class QueueMode {
    /** Preempts any active or queued utterance immediately (High Priority obstacle alerts). */
    FLUSH,

    /** Appends after current speech completes (Normal Priority navigation and system cues). */
    ADD
}

/**
 * Outcome of a single TTS utterance request.
 */
sealed class TtsResult {
    data object Success : TtsResult()
    data object Interrupted : TtsResult()
    data class Failure(val reason: String, val errorCode: Int = -1) : TtsResult()
}

/**
 * Isolated Text-to-Speech abstraction enabling unit testing without Android OS bindings.
 * All audio synthesis is strictly transient in memory with zero disk output (NFR-05).
 */
interface TtsEngine {
    val isReady: StateFlow<Boolean>
    val isSpeaking: StateFlow<Boolean>

    /**
     * Initializes the TTS engine for the specified [locale].
     * @return true if initialization succeeded and the locale is usable.
     */
    suspend fun initialize(locale: Locale = Locale.US): Boolean

    /**
     * Speaks [text] using [queueMode] and suspends until utterance completion, interruption,
     * or failure. Invokes [onFailure] explicitly if speech synthesis fails.
     */
    suspend fun speakAndAwait(
        text: String,
        queueMode: QueueMode = QueueMode.ADD,
        onFailure: ((String) -> Unit)? = null
    ): TtsResult

    /** Stops any ongoing speech immediately. */
    fun stop()

    /** Releases underlying TTS resources cleanly. */
    fun shutdown()
}
