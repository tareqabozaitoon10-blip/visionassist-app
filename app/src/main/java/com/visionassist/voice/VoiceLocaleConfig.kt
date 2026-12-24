package com.visionassist.voice

import android.content.Context
import com.example.visiondetection.R
import com.visionassist.audio.AudioPriorityManager
import com.visionassist.audio.SpatialZone
import java.util.Locale

/**
 * Centralized locale, spoken prompts, obstacle phrase templates, Vosk grammars, and intent
 * keyword lists backed by Android `res/values/strings.xml` (TECH_SPEC Item 4 & Item 15).
 *
 * Adding a new language (e.g., `values-ar/strings.xml`) requires zero changes to
 * [VoiceController] or [IntentClassifier].
 */
data class VoiceLocaleConfig(
    val locale: Locale = Locale.US,
    val readyPrompt: String,
    val safetyDisclaimer: String,
    val askDestinationPrompt: String,
    val repeatDestinationPrompt: String,
    val destinationAbortedPrompt: String,
    val destinationNotFoundPrompt: String,
    val confirmDestinationSuffix: String,
    val repeatConfirmationPrompt: String,
    val confirmationAbortedPrompt: String,
    val destinationConfirmedPrompt: String,
    val navigationStoppedPrompt: String,
    val noActiveNavigationPrompt: String,
    val cancelledPrompt: String,
    val repeatStopPrompt: String,
    val stopUnclearPrompt: String,
    val micPermissionRequiredPrompt: String,
    val initializationFailedPrompt: String,
    val retryingPrompt: String,
    val arrivedPrompt: String,
    val obstacleAheadTemplate: String,
    val zoneLeftLabel: String,
    val zoneCenterLabel: String,
    val zoneRightLabel: String,
    val unknownToken: String,
    val wakeWordPhrases: List<String>,
    val activeSessionPhrases: List<String>,
    val yesKeywords: List<String>,
    val noKeywords: List<String>,
    val cancelKeywords: List<String>,
    val stopNavigationKeywords: List<String>,
    val retryKeywords: List<String>,
    val repeatKeywords: List<String>
) {
    /**
     * Builds the strict Vosk JSON grammar for passive wake-word listening:
     * `["hey vision", "[unk]"]`.
     */
    fun wakeWordGrammarJson(): String = buildVoskGrammarJson(wakeWordPhrases, unknownToken)

    /**
     * Builds the strict Vosk JSON grammar for active navigation session interruption:
     * `["stop navigation", "cancel", "retry", "repeat", "[unk]"]`.
     */
    fun activeSessionGrammarJson(): String = buildVoskGrammarJson(activeSessionPhrases, unknownToken)

    /**
     * Builds the destination confirmation prompt keeping total length strictly `<= 12 words`
     * so the mandatory `"Is this destination correct? Say Yes or No."` question is never truncated.
     */
    fun confirmDestinationPrompt(destinationName: String): String {
        val suffixWords = confirmDestinationSuffix.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size
        val allowedDestinationWords = (AudioPriorityManager.MAX_WORDS - suffixWords).coerceAtLeast(1)
        val trimmedDestination = AudioPriorityManager.enforceWordLimit(
            destinationName,
            maxWords = allowedDestinationWords
        )
        return if (trimmedDestination.isBlank()) {
            confirmDestinationSuffix
        } else {
            "$trimmedDestination. $confirmDestinationSuffix"
        }
    }

    /**
     * Formats a concise directional obstacle alert (e.g., `"Car ahead center"`).
     */
    fun formatObstacleAlert(obstacleClass: String, zone: SpatialZone): String {
        val zoneLabel = when (zone) {
            SpatialZone.LEFT -> zoneLeftLabel
            SpatialZone.CENTER -> zoneCenterLabel
            SpatialZone.RIGHT -> zoneRightLabel
        }
        val cleanClass = obstacleClass.trim().replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(locale) else ch.toString()
        }
        return AudioPriorityManager.enforceWordLimit(
            String.format(locale, obstacleAheadTemplate, cleanClass, zoneLabel)
        )
    }

    companion object {
        private fun buildVoskGrammarJson(phrases: List<String>, unknownToken: String): String {
            val allTokens = buildList {
                phrases.map { it.trim().lowercase(Locale.US) }
                    .filter { it.isNotEmpty() }
                    .forEach { add(it) }
                if (unknownToken.isNotBlank() && !contains(unknownToken)) {
                    add(unknownToken)
                }
            }
            return allTokens.joinToString(
                prefix = "[",
                postfix = "]",
                separator = ", "
            ) { token ->
                val escaped = token.replace("\\", "\\\\").replace("\"", "\\\"")
                "\"$escaped\""
            }
        }

        /**
         * Loads all prompts and keyword arrays from Android string resources for [locale].
         */
        fun fromResources(context: Context, locale: Locale = Locale.US): VoiceLocaleConfig {
            val res = context.resources
            return VoiceLocaleConfig(
                locale = locale,
                readyPrompt = res.getString(R.string.voice_prompt_ready),
                safetyDisclaimer = res.getString(R.string.voice_prompt_safety_disclaimer),
                askDestinationPrompt = res.getString(R.string.voice_prompt_ask_destination),
                repeatDestinationPrompt = res.getString(R.string.voice_prompt_repeat_destination),
                destinationAbortedPrompt = res.getString(R.string.voice_prompt_destination_aborted),
                destinationNotFoundPrompt = res.getString(R.string.voice_prompt_destination_not_found),
                confirmDestinationSuffix = res.getString(R.string.voice_prompt_confirm_destination_suffix),
                repeatConfirmationPrompt = res.getString(R.string.voice_prompt_repeat_confirmation),
                confirmationAbortedPrompt = res.getString(R.string.voice_prompt_confirmation_aborted),
                destinationConfirmedPrompt = res.getString(R.string.voice_prompt_destination_confirmed),
                navigationStoppedPrompt = res.getString(R.string.voice_prompt_navigation_stopped),
                noActiveNavigationPrompt = res.getString(R.string.voice_prompt_no_active_navigation),
                cancelledPrompt = res.getString(R.string.voice_prompt_cancelled),
                repeatStopPrompt = res.getString(R.string.voice_prompt_repeat_stop),
                stopUnclearPrompt = res.getString(R.string.voice_prompt_stop_unclear),
                micPermissionRequiredPrompt = res.getString(R.string.voice_prompt_mic_permission_required),
                initializationFailedPrompt = res.getString(R.string.voice_prompt_init_failed),
                retryingPrompt = res.getString(R.string.voice_prompt_retrying),
                arrivedPrompt = res.getString(R.string.voice_prompt_arrived),
                obstacleAheadTemplate = res.getString(R.string.voice_obstacle_ahead_template),
                zoneLeftLabel = res.getString(R.string.voice_zone_left),
                zoneCenterLabel = res.getString(R.string.voice_zone_center),
                zoneRightLabel = res.getString(R.string.voice_zone_right),
                unknownToken = res.getString(R.string.voice_grammar_unk),
                wakeWordPhrases = res.getStringArray(R.array.voice_grammar_wake_word).toList(),
                activeSessionPhrases = res.getStringArray(R.array.voice_grammar_active_session).toList(),
                yesKeywords = res.getStringArray(R.array.voice_keywords_yes).toList(),
                noKeywords = res.getStringArray(R.array.voice_keywords_no).toList(),
                cancelKeywords = res.getStringArray(R.array.voice_keywords_cancel).toList(),
                stopNavigationKeywords = res.getStringArray(R.array.voice_keywords_stop_navigation).toList(),
                retryKeywords = res.getStringArray(R.array.voice_keywords_retry).toList(),
                repeatKeywords = res.getStringArray(R.array.voice_keywords_repeat).toList()
            )
        }

        /**
         * Pure JVM English (`Locale.US`) configuration mirroring `res/values/strings.xml`,
         * enabling deterministic JUnit 5 tests without requiring an Android Context.
         */
        fun englishDefault(): VoiceLocaleConfig = VoiceLocaleConfig(
            locale = Locale.US,
            readyPrompt = "VisionAssist is ready",
            safetyDisclaimer = "Alerts assist your awareness only; stay cautious while walking.",
            askDestinationPrompt = "Where would you like to go?",
            repeatDestinationPrompt = "I did not catch that. Where would you like to go?",
            destinationAbortedPrompt = "Could not understand destination. Returning to idle.",
            destinationNotFoundPrompt = "Place not found. Please say another destination.",
            confirmDestinationSuffix = "Is this destination correct? Say Yes or No.",
            repeatConfirmationPrompt = "Please say Yes, No, or Cancel.",
            confirmationAbortedPrompt = "Confirmation unclear. Returning to idle.",
            destinationConfirmedPrompt = "Destination confirmed. Starting navigation.",
            navigationStoppedPrompt = "Navigation stopped",
            noActiveNavigationPrompt = "No active navigation session",
            cancelledPrompt = "Request cancelled. Returning to idle.",
            repeatStopPrompt = "Please say Stop navigation or Cancel.",
            stopUnclearPrompt = "Command unclear. Navigation remains active.",
            micPermissionRequiredPrompt = "Microphone permission is required to use VisionAssist.",
            initializationFailedPrompt = "Initialization failed. Say Retry or Cancel.",
            retryingPrompt = "Retrying now.",
            arrivedPrompt = "You have arrived to your destination",
            obstacleAheadTemplate = "%1\$s ahead %2\$s",
            zoneLeftLabel = "left",
            zoneCenterLabel = "center",
            zoneRightLabel = "right",
            unknownToken = "[unk]",
            wakeWordPhrases = listOf("hey vision"),
            activeSessionPhrases = listOf("stop navigation", "cancel", "retry", "repeat"),
            yesKeywords = listOf(
                "yes", "yeah", "yep", "correct", "confirm", "confirmed",
                "affirmative", "right", "okay", "ok", "sure"
            ),
            noKeywords = listOf("no", "nope", "wrong", "incorrect", "negative", "change", "different"),
            cancelKeywords = listOf("cancel", "cancel navigation", "abort", "never mind", "nevermind", "exit", "quit"),
            stopNavigationKeywords = listOf("stop navigation", "stop", "end navigation", "halt navigation", "stop route", "end route"),
            retryKeywords = listOf("retry", "try again", "reconnect"),
            repeatKeywords = listOf("repeat", "say again", "say that again", "pardon")
        )
    }
}
