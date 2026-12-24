package com.visionassist.voice

import java.util.Locale

/**
 * Sealed voice intents produced by [IntentClassifier] (FR-02, FR-04, FR-05, FR-14).
 */
sealed class VoiceIntent {
    data object ConfirmYes : VoiceIntent()
    data object RejectNo : VoiceIntent()
    data object Cancel : VoiceIntent()
    data object StopNavigation : VoiceIntent()
    data object Retry : VoiceIntent()
    data object Repeat : VoiceIntent()
    data class DestinationText(val destination: String) : VoiceIntent()
    data object Unclear : VoiceIntent()
}

/**
 * Active dialog stage guiding intent disambiguation in [IntentClassifier].
 */
enum class IntentContext {
    /** General standalone classification across all supported intents. */
    GENERAL,

    /** Open-ended destination capture (UC-02); allows Cancel/Stop/Repeat or destination text. */
    DESTINATION_ENTRY,

    /** Explicit Yes/No/Cancel confirmation (UC-03); rejects unrelated chatter as Unclear. */
    CONFIRMATION,

    /** Active navigation session (UC-09 / Figure 4); only Stop/Cancel/Retry/Repeat apply. */
    ACTIVE_SESSION
}

/**
 * Pure Kotlin, locale-aware intent classifier backed by [VoiceLocaleConfig] keyword lists.
 *
 * Uses whole-word phrase boundary matching so destination names like `"North Hospital"` never
 * collide with short keywords like `"no"`. Processes transcripts strictly in memory (NFR-05).
 */
class IntentClassifier(
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.englishDefault()
) {
    val activeLocale: Locale
        get() = localeConfig.locale

    private val yesPatterns: List<Regex> = compileKeywordPatterns(localeConfig.yesKeywords)
    private val noPatterns: List<Regex> = compileKeywordPatterns(localeConfig.noKeywords)
    private val cancelPatterns: List<Regex> = compileKeywordPatterns(localeConfig.cancelKeywords)
    private val stopNavPatterns: List<Regex> = compileKeywordPatterns(localeConfig.stopNavigationKeywords)
    private val retryPatterns: List<Regex> = compileKeywordPatterns(localeConfig.retryKeywords)
    private val repeatPatterns: List<Regex> = compileKeywordPatterns(localeConfig.repeatKeywords)

    /**
     * Classifies a transient speech transcript into a sealed [VoiceIntent].
     */
    fun classify(
        transcript: String?,
        context: IntentContext = IntentContext.GENERAL
    ): VoiceIntent {
        val raw = transcript?.trim().orEmpty()
        if (raw.isEmpty()) return VoiceIntent.Unclear

        val normalized = normalize(raw)
        if (normalized.isEmpty() || normalized == localeConfig.unknownToken.lowercase(activeLocale)) {
            return VoiceIntent.Unclear
        }

        // Control intents checked in priority order across all contexts.
        if (matchesAny(normalized, stopNavPatterns)) return VoiceIntent.StopNavigation
        if (matchesAny(normalized, cancelPatterns)) return VoiceIntent.Cancel
        if (matchesAny(normalized, retryPatterns)) return VoiceIntent.Retry
        if (matchesAny(normalized, repeatPatterns)) return VoiceIntent.Repeat

        return when (context) {
            IntentContext.CONFIRMATION -> classifyConfirmation(normalized)
            IntentContext.ACTIVE_SESSION -> VoiceIntent.Unclear
            IntentContext.DESTINATION_ENTRY -> classifyDestination(raw, normalized)
            IntentContext.GENERAL -> classifyGeneral(raw, normalized)
        }
    }

    private fun classifyConfirmation(normalized: String): VoiceIntent {
        val isYes = matchesAny(normalized, yesPatterns)
        val isNo = matchesAny(normalized, noPatterns)
        return when {
            isYes && !isNo -> VoiceIntent.ConfirmYes
            isNo && !isYes -> VoiceIntent.RejectNo
            else -> VoiceIntent.Unclear
        }
    }

    private fun classifyDestination(raw: String, normalized: String): VoiceIntent {
        val cleaned = cleanDestinationText(raw)
        val alphanumericCount = normalized.count { it.isLetterOrDigit() }
        return if (cleaned.isNotEmpty() && alphanumericCount >= MIN_DESTINATION_ALPHANUMERIC_CHARS) {
            VoiceIntent.DestinationText(cleaned)
        } else {
            VoiceIntent.Unclear
        }
    }

    private fun classifyGeneral(raw: String, normalized: String): VoiceIntent {
        val isYes = matchesAny(normalized, yesPatterns)
        val isNo = matchesAny(normalized, noPatterns)
        if (isYes && !isNo) return VoiceIntent.ConfirmYes
        if (isNo && !isYes) return VoiceIntent.RejectNo
        return classifyDestination(raw, normalized)
    }

    private fun normalize(text: String): String {
        val lower = text.lowercase(activeLocale)
        if (lower.trim() == localeConfig.unknownToken.lowercase(activeLocale)) {
            return lower.trim()
        }
        return lower
            .replace(PUNCTUATION_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun cleanDestinationText(raw: String): String {
        return raw
            .trim()
            .trimEnd('.', ',', '!', '?', ';', ':')
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun compileKeywordPatterns(keywords: List<String>): List<Regex> {
        return keywords
            .asSequence()
            .map { normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
            .map { phrase -> Regex("(^|\\s)${Regex.escape(phrase)}(\\s|$)") }
            .toList()
    }

    private fun matchesAny(normalized: String, patterns: List<Regex>): Boolean {
        return patterns.any { it.containsMatchIn(normalized) }
    }

    companion object {
        private const val MIN_DESTINATION_ALPHANUMERIC_CHARS = 2
        private val PUNCTUATION_REGEX = Regex("[.,!?;:'\"()\\[\\]{}\\-_/\\\\]+")
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
