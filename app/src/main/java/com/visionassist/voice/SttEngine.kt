package com.visionassist.voice

import java.util.Locale

/**
 * Outcome of a single Speech-to-Text dictation pass.
 */
sealed class SttResult {
    data class Success(
        val transcript: String,
        val alternatives: List<String> = emptyList()
    ) : SttResult()

    data object Unclear : SttResult()
    data object Timeout : SttResult()
    data class Error(val code: Int, val message: String) : SttResult()
}

/**
 * Isolated Speech-to-Text abstraction wrapping Android native speech recognition.
 * Transcribed text is processed strictly in transient memory (NFR-05).
 */
interface SttEngine {
    /**
     * Performs a single bounded speech dictation turn using [locale].
     * Implementations wrapping Android `SpeechRecognizer` must execute on `Dispatchers.Main`.
     */
    suspend fun listenOnce(
        locale: Locale = Locale.US,
        promptHint: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): SttResult

    /** Cancels any active dictation session immediately. */
    fun cancel()

    /** Releases underlying recognition resources. */
    fun destroy()

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
    }
}
