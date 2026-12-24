package com.visionassist.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Horizontal spatial zones defined by FR-12 and TECH_SPEC Item 10.
 */
enum class SpatialZone {
    LEFT,
    CENTER,
    RIGHT
}

/**
 * Deduplication key representing an obstacle class within a spatial zone.
 */
data class ObstacleKey(
    val obstacleClass: String,
    val zone: SpatialZone
) {
    fun normalized(): ObstacleKey = copy(obstacleClass = obstacleClass.trim().lowercase(Locale.US))
}

/**
 * High-priority obstacle alert payload submitted to [AudioPriorityManager].
 */
data class ObstacleAlert(
    val obstacleClass: String,
    val zone: SpatialZone,
    val spokenText: String
) {
    val key: ObstacleKey
        get() = ObstacleKey(obstacleClass, zone).normalized()
}

/**
 * Outcome of dispatching an utterance through [AudioPriorityManager].
 */
sealed class AudioDispatchResult {
    data object Spoken : AudioDispatchResult()
    data object Interrupted : AudioDispatchResult()
    data object SuppressedCooldown : AudioDispatchResult()
    data object Deferred : AudioDispatchResult()
    data class FallbackHaptic(val reason: String) : AudioDispatchResult()
    data class Failed(val reason: String) : AudioDispatchResult()
}

/**
 * Unified Audio Priority Manager arbitrating High-Priority obstacle warnings against
 * Normal-Priority navigation and system cues (FR-13, NFR-02, UC-06, UC-08, TECH_SPEC Items 12–13).
 *
 * Guarantees:
 * - High-priority obstacle alerts immediately preempt routine audio via [QueueMode.FLUSH].
 * - Normal-priority cues dispatch via [QueueMode.ADD] strictly when [isHighPriorityActive] is false.
 * - All spoken strings are programmatically capped at `<= 12 words` (NFR-02).
 * - Identical `(obstacleClass, spatialZone)` alerts are deduplicated for 3.0 seconds, resetting
 *   immediately once absent from 2 consecutive observation frames (UC-08 Alt 1a).
 * - Automatic fallback to [HapticAlertController.triggerUrgentAlert] on TTS failure (UC-08 Exc 5a).
 * - Strictly stateless in-memory operation (zero disk persistence per NFR-05).
 */
class AudioPriorityManager(
    private val ttsEngine: TtsEngine,
    private val hapticFallbackController: HapticAlertController,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxWords: Int = MAX_WORDS,
    private val cooldownMs: Long = OBSTACLE_COOLDOWN_MS,
    private val clearFramesThreshold: Int = CLEAR_FRAMES_THRESHOLD
) {
    private val activeHighPriorityCount = AtomicInteger(0)
    private val activeSpeechCount = AtomicInteger(0)

    private val cooldownLock = Any()
    private val lastAlertTimestampMs = ConcurrentHashMap<ObstacleKey, Long>()
    private val consecutiveClearFrames = ConcurrentHashMap<ObstacleKey, Int>()

    private val _isHighPriorityActive = MutableStateFlow(false)
    val isHighPriorityActive: StateFlow<Boolean> = _isHighPriorityActive.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    /**
     * Dispatches a High-Priority obstacle warning.
     * Enforces 3-second `(class, zone)` cooldown deduplication, truncates to `<= 12 words`,
     * preempts any active normal speech with [QueueMode.FLUSH], and automatically triggers
     * [HapticAlertController.triggerUrgentAlert] on TTS failure.
     */
    suspend fun speakObstacleAlert(alert: ObstacleAlert): AudioDispatchResult {
        val key = alert.key
        val now = clockMs()

        synchronized(cooldownLock) {
            val lastTime = lastAlertTimestampMs[key]
            if (lastTime != null && (now - lastTime) < cooldownMs) {
                consecutiveClearFrames[key] = 0
                return AudioDispatchResult.SuppressedCooldown
            }
            lastAlertTimestampMs[key] = now
            consecutiveClearFrames[key] = 0
        }

        val conciseText = enforceWordLimit(alert.spokenText, maxWords)
        if (conciseText.isBlank()) {
            return AudioDispatchResult.Failed("Empty obstacle alert text")
        }

        incrementHighPriority()
        incrementSpeech()
        return try {
            when (val result = ttsEngine.speakAndAwait(conciseText, QueueMode.FLUSH)) {
                is TtsResult.Success -> AudioDispatchResult.Spoken
                is TtsResult.Interrupted -> AudioDispatchResult.Interrupted
                is TtsResult.Failure -> {
                    hapticFallbackController.triggerUrgentAlert()
                    AudioDispatchResult.FallbackHaptic(result.reason)
                }
            }
        } finally {
            decrementSpeech()
            decrementHighPriority()
        }
    }

    /**
     * Dispatches a Normal-Priority navigation or routine cue.
     * Only dispatches via [QueueMode.ADD] when [isHighPriorityActive] is false (`[No High Alert]`).
     * Enforces `<= 12 words`. Optionally triggers haptic fallback on TTS failure.
     */
    suspend fun speakNormal(
        text: String,
        triggerHapticOnFailure: Boolean = true
    ): AudioDispatchResult {
        if (_isHighPriorityActive.value) {
            return AudioDispatchResult.Deferred
        }

        val conciseText = enforceWordLimit(text, maxWords)
        if (conciseText.isBlank()) {
            return AudioDispatchResult.Failed("Empty normal cue text")
        }

        incrementSpeech()
        return try {
            when (val result = ttsEngine.speakAndAwait(conciseText, QueueMode.ADD)) {
                is TtsResult.Success -> AudioDispatchResult.Spoken
                is TtsResult.Interrupted -> AudioDispatchResult.Interrupted
                is TtsResult.Failure -> {
                    if (triggerHapticOnFailure) {
                        hapticFallbackController.triggerUrgentAlert()
                        AudioDispatchResult.FallbackHaptic(result.reason)
                    } else {
                        AudioDispatchResult.Failed(result.reason)
                    }
                }
            }
        } finally {
            decrementSpeech()
        }
    }

    /**
     * Speaks a voice-interaction system prompt (activation, disclaimer, destination prompt,
     * confirmation, or stop notice). Enforces `<= 12 words` and awaits completion for strict
     * half-duplex microphone gating.
     */
    suspend fun speakSystemPrompt(
        text: String,
        queueMode: QueueMode = QueueMode.ADD,
        triggerHapticOnFailure: Boolean = false
    ): AudioDispatchResult {
        if (queueMode == QueueMode.ADD && _isHighPriorityActive.value) {
            return AudioDispatchResult.Deferred
        }

        val conciseText = enforceWordLimit(text, maxWords)
        if (conciseText.isBlank()) {
            return AudioDispatchResult.Failed("Empty system prompt text")
        }

        incrementSpeech()
        return try {
            when (val result = ttsEngine.speakAndAwait(conciseText, queueMode)) {
                is TtsResult.Success -> AudioDispatchResult.Spoken
                is TtsResult.Interrupted -> AudioDispatchResult.Interrupted
                is TtsResult.Failure -> {
                    if (triggerHapticOnFailure) {
                        hapticFallbackController.triggerUrgentAlert()
                        AudioDispatchResult.FallbackHaptic(result.reason)
                    } else {
                        AudioDispatchResult.Failed(result.reason)
                    }
                }
            }
        } finally {
            decrementSpeech()
        }
    }

    /**
     * Updates obstacle presence tracking after each frame (UC-08 Alt 1a, TECH_SPEC Item 12).
     * Immediately resets the cooldown for any previously alerted `(class, zone)` that has
     * disappeared for [clearFramesThreshold] (2) consecutive frames.
     */
    fun onObstacleFrameObserved(visibleObstacles: Set<ObstacleKey>) {
        val normalizedVisible = visibleObstacles.map { it.normalized() }.toSet()
        synchronized(cooldownLock) {
            val trackedKeys = lastAlertTimestampMs.keys.toList()
            for (key in trackedKeys) {
                if (key in normalizedVisible) {
                    consecutiveClearFrames[key] = 0
                } else {
                    val missCount = (consecutiveClearFrames[key] ?: 0) + 1
                    if (missCount >= clearFramesThreshold) {
                        lastAlertTimestampMs.remove(key)
                        consecutiveClearFrames.remove(key)
                    } else {
                        consecutiveClearFrames[key] = missCount
                    }
                }
            }
        }
    }

    /** Clears all in-memory cooldown state (e.g., on session termination). */
    fun clearCooldowns() {
        synchronized(cooldownLock) {
            lastAlertTimestampMs.clear()
            consecutiveClearFrames.clear()
        }
    }

    /** Stops ongoing TTS and haptics and clears transient cooldown state. */
    fun stopAll() {
        ttsEngine.stop()
        hapticFallbackController.cancel()
        clearCooldowns()
        activeHighPriorityCount.set(0)
        activeSpeechCount.set(0)
        _isHighPriorityActive.value = false
        _isSpeaking.value = false
    }

    private fun incrementHighPriority() {
        if (activeHighPriorityCount.incrementAndGet() > 0) {
            _isHighPriorityActive.value = true
        }
    }

    private fun decrementHighPriority() {
        val remaining = activeHighPriorityCount.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            activeHighPriorityCount.set(0)
            _isHighPriorityActive.value = false
        }
    }

    private fun incrementSpeech() {
        if (activeSpeechCount.incrementAndGet() > 0) {
            _isSpeaking.value = true
        }
    }

    private fun decrementSpeech() {
        val remaining = activeSpeechCount.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            activeSpeechCount.set(0)
            _isSpeaking.value = false
        }
    }

    companion object {
        const val MAX_WORDS: Int = 12
        const val OBSTACLE_COOLDOWN_MS: Long = 3_000L
        const val CLEAR_FRAMES_THRESHOLD: Int = 2

        private val WHITESPACE_REGEX = Regex("\\s+")

        /**
         * Enforces NFR-02 conciseness constraint by trimming and truncating any utterance
         * exceeding [maxWords] words.
         */
        fun enforceWordLimit(text: String, maxWords: Int = MAX_WORDS): String {
            require(maxWords > 0) { "maxWords must be positive" }
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return ""
            val words = trimmed.split(WHITESPACE_REGEX)
            return if (words.size <= maxWords) {
                words.joinToString(" ")
            } else {
                words.take(maxWords).joinToString(" ")
            }
        }
    }
}
