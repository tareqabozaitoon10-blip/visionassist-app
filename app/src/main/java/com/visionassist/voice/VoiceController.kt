package com.visionassist.voice

import com.visionassist.audio.AudioPriorityManager
import com.visionassist.audio.QueueMode
import com.visionassist.audio.TtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Transient in-memory destination candidate produced by [DestinationResolver] (UC-02 / UC-03).
 */
data class ResolvedDestination(
    val displayName: String,
    val latitude: Double? = null,
    val longitude: Double? = null
)

/**
 * Pluggable destination resolution boundary (Geocoding API will be injected in a later step).
 * Defaults to a stateless pass-through resolver for isolated Voice/Audio layer verification.
 */
fun interface DestinationResolver {
    suspend fun resolve(query: String): ResolvedDestination?
}

/**
 * Runtime microphone permission status provider (FR-01, UC-01 Exc 2a, Figure 2).
 */
fun interface MicPermissionProvider {
    fun isMicrophonePermissionGranted(): Boolean
}

/**
 * Observable finite states of [VoiceController] (Section 4.1, Figure 2, TECH_SPEC Item 2).
 */
sealed class VoiceState {
    data object Idle : VoiceState()
    data object Initializing : VoiceState()
    data object ListeningForWakeWord : VoiceState()
    data object Activating : VoiceState()
    data class ListeningForDestination(val attempt: Int, val maxAttempts: Int) : VoiceState()
    data class ResolvingDestination(val query: String) : VoiceState()
    data class ConfirmingDestination(
        val destinationLabel: String,
        val attempt: Int,
        val maxAttempts: Int
    ) : VoiceState()

    data class ActiveNavigation(val destinationLabel: String) : VoiceState()
    data class ConfirmingStop(
        val destinationLabel: String,
        val attempt: Int,
        val maxAttempts: Int
    ) : VoiceState()

    data class Fault(val reason: String) : VoiceState()
}

/**
 * Outbound lifecycle events emitted by [VoiceController] for UI monitoring and downstream modules.
 */
sealed class VoiceControllerEvent {
    data object WakeWordActivated : VoiceControllerEvent()
    data class TranscriptCaptured(val transcript: String, val intent: VoiceIntent) : VoiceControllerEvent()
    data class DestinationConfirmed(val destination: ResolvedDestination) : VoiceControllerEvent()
    data class NavigationStopped(val reason: String) : VoiceControllerEvent()
    data object RepeatRequested : VoiceControllerEvent()
    data object RetryRequested : VoiceControllerEvent()
    data class AbortedToIdle(val reason: String) : VoiceControllerEvent()
    data class Error(val reason: String) : VoiceControllerEvent()
}

/**
 * Hands-free Voice Interaction state machine (FR-01–FR-05, FR-14, UC-01–UC-03, UC-09, TECH_SPEC).
 *
 * Enforces:
 * - Activation sequence: `"Hey Vision"` -> `"VisionAssist is ready"` -> 9-word safety disclaimer
 *   -> `"Where would you like to go?"`.
 * - Strict half-duplex microphone gating: neither Vosk nor Android STT ever listens while TTS
 *   is speaking; a 150 ms mic handoff delay separates Vosk release and STT / resume acquisition.
 * - Exact bounded retries:
 *   - 3 destination entry retries (UC-02 Alt 4a)
 *   - 2 confirmation retries (UC-03 Alt 4b)
 *   - 2 stop/cancel retries while keeping active navigation/obstacle alerts running (UC-09 Alt 2a)
 * - Strictly stateless in-memory operation with zero disk persistence (NFR-05).
 */
class VoiceController(
    private val wakeWordEngine: WakeWordEngine,
    private val sttEngine: SttEngine,
    private val ttsEngine: TtsEngine,
    private val audioPriorityManager: AudioPriorityManager,
    private val intentClassifier: IntentClassifier,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.englishDefault(),
    private val micPermissionProvider: MicPermissionProvider = MicPermissionProvider { true },
    private val destinationResolver: DestinationResolver = DestinationResolver { query ->
        ResolvedDestination(displayName = query)
    },
    private val micHandoffDelayMs: Long = DEFAULT_MIC_HANDOFF_DELAY_MS
) {
    private val interactionMutex = Mutex()
    private var collectorJob: Job? = null
    private var activeFlowJob: Job? = null

    private val _state = MutableStateFlow<VoiceState>(VoiceState.Idle)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<VoiceControllerEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<VoiceControllerEvent> = _events.asSharedFlow()

    private val _lastTranscript = MutableStateFlow<String?>(null)
    val lastTranscript: StateFlow<String?> = _lastTranscript.asStateFlow()

    /**
     * Initializes TTS and offline Vosk wake-word listening within [scope].
     * Checks microphone permission first (UC-01 Exc 2a).
     */
    suspend fun start(scope: CoroutineScope): Boolean {
        _state.value = VoiceState.Initializing

        val ttsReady = ttsEngine.initialize(localeConfig.locale)
        if (!micPermissionProvider.isMicrophonePermissionGranted()) {
            if (ttsReady) {
                speakHalfDuplex(localeConfig.micPermissionRequiredPrompt)
            }
            _state.value = VoiceState.Fault("Microphone permission required")
            _events.tryEmit(VoiceControllerEvent.Error("Microphone permission required"))
            return false
        }

        val wakeReady = wakeWordEngine.initialize()
        if (!wakeReady) {
            if (ttsReady) {
                speakHalfDuplex(localeConfig.initializationFailedPrompt)
            }
            _state.value = VoiceState.Fault("Wake-word model initialization failed")
            _events.tryEmit(VoiceControllerEvent.Error("Wake-word model initialization failed"))
            return false
        }

        collectorJob?.cancel()
        collectorJob = scope.launch {
            wakeWordEngine.events.collect { event ->
                handleWakeWordEvent(event, scope)
            }
        }

        wakeWordEngine.startListening(WakeWordListeningMode.WAKE_WORD)
        _state.value = VoiceState.ListeningForWakeWord
        return true
    }

    /**
     * Stops wake-word observation and active voice flows cleanly without destroying engines.
     */
    suspend fun stop() {
        activeFlowJob?.cancel()
        activeFlowJob = null
        collectorJob?.cancel()
        collectorJob = null
        sttEngine.cancel()
        wakeWordEngine.pauseListening()
        audioPriorityManager.stopAll()
        _lastTranscript.value = null
        _state.value = VoiceState.Idle
    }

    /**
     * Releases all engine resources cleanly.
     */
    fun release() {
        activeFlowJob?.cancel()
        activeFlowJob = null
        collectorJob?.cancel()
        collectorJob = null
        sttEngine.destroy()
        wakeWordEngine.release()
        ttsEngine.shutdown()
        _lastTranscript.value = null
        _state.value = VoiceState.Idle
    }

    /**
     * Executes the complete activation -> destination entry -> confirmation dialog flow
     * triggered by `"Hey Vision"` (UC-01 -> UC-02 -> UC-03).
     *
     * Exposed as a `suspend` function for direct deterministic testing as well as wake-word dispatch.
     */
    suspend fun onWakeWordTriggered() = interactionMutex.withLock {
        if (!micPermissionProvider.isMicrophonePermissionGranted()) {
            wakeWordEngine.pauseListening()
            speakHalfDuplex(localeConfig.micPermissionRequiredPrompt)
            _state.value = VoiceState.Fault("Microphone permission required")
            _events.tryEmit(VoiceControllerEvent.Error("Microphone permission required"))
            return@withLock
        }

        _state.value = VoiceState.Activating
        _events.tryEmit(VoiceControllerEvent.WakeWordActivated)

        // Half-duplex: strictly release Vosk mic before speaking any activation prompt.
        wakeWordEngine.pauseListening()

        // Exact activation sequence per UC-01 Step 4 & TECH_SPEC Item 15:
        // 1. "VisionAssist is ready"
        // 2. 9-word safety disclaimer
        // 3. "Where would you like to go?"
        speakHalfDuplex(localeConfig.readyPrompt)
        speakHalfDuplex(localeConfig.safetyDisclaimer)
        speakHalfDuplex(localeConfig.askDestinationPrompt)

        runDestinationAndConfirmationFlow()
    }

    /**
     * Executes the bounded 2-retry Stop/Cancel STT dialog during an active navigation session
     * while keeping obstacle alerting active (UC-09 Alt 2a).
     *
     * @return true if navigation was stopped, false if unclear after 2 retries or no active session.
     */
    suspend fun requestStopNavigationViaStt(): Boolean = interactionMutex.withLock {
        val activeState = _state.value as? VoiceState.ActiveNavigation
        if (activeState == null) {
            wakeWordEngine.pauseListening()
            speakHalfDuplex(localeConfig.noActiveNavigationPrompt)
            if (_state.value is VoiceState.ListeningForWakeWord) {
                resumeWakeWordWithHandoff(WakeWordListeningMode.WAKE_WORD)
            }
            return@withLock false
        }

        wakeWordEngine.pauseListening()

        var stopRetries = 0
        while (stopRetries < MAX_STOP_CANCEL_RETRIES) {
            _state.value = VoiceState.ConfirmingStop(
                destinationLabel = activeState.destinationLabel,
                attempt = stopRetries + 1,
                maxAttempts = MAX_STOP_CANCEL_RETRIES
            )

            val sttResult = listenViaSttWithHandoff(localeConfig.repeatStopPrompt)
            val intent = classifySttResult(sttResult, IntentContext.ACTIVE_SESSION)

            when (intent) {
                is VoiceIntent.StopNavigation, is VoiceIntent.Cancel -> {
                    completeStopNavigation("Stopped by user voice command")
                    return@withLock true
                }
                else -> {
                    stopRetries++
                    if (stopRetries < MAX_STOP_CANCEL_RETRIES) {
                        speakHalfDuplex(localeConfig.repeatStopPrompt)
                    } else {
                        speakHalfDuplex(localeConfig.stopUnclearPrompt)
                        _state.value = VoiceState.ActiveNavigation(activeState.destinationLabel)
                        resumeWakeWordWithHandoff(WakeWordListeningMode.ACTIVE_SESSION)
                        return@withLock false
                    }
                }
            }
        }
        false
    }

    /**
     * Immediately stops an active navigation session (e.g., from offline Vosk active-session
     * command `"stop navigation"` / `"cancel"`, or explicit debug command).
     */
    suspend fun stopNavigation(reason: String = "Stopped by user") = interactionMutex.withLock {
        if (_state.value !is VoiceState.ActiveNavigation && _state.value !is VoiceState.ConfirmingStop) {
            wakeWordEngine.pauseListening()
            speakHalfDuplex(localeConfig.noActiveNavigationPrompt)
            if (wakeWordEngine.isModelLoaded.value) {
                resumeWakeWordWithHandoff(WakeWordListeningMode.WAKE_WORD)
            }
            return@withLock
        }
        wakeWordEngine.pauseListening()
        completeStopNavigation(reason)
    }

    /**
     * Returns the voice state machine to passive wake-word mode after the navigation
     * engine reports arrival. The arrival announcement itself is spoken by the shared
     * audio-priority bridge before this method is called.
     */
    suspend fun onNavigationCompleted() = interactionMutex.withLock {
        if (_state.value !is VoiceState.ActiveNavigation) return@withLock
        wakeWordEngine.pauseListening()
        _state.value = VoiceState.ListeningForWakeWord
        resumeWakeWordWithHandoff(WakeWordListeningMode.WAKE_WORD)
    }

    private suspend fun runDestinationAndConfirmationFlow() {
        var destRetries = 0
        var repeatGuards = 0

        while (destRetries < MAX_DESTINATION_RETRIES) {
            _state.value = VoiceState.ListeningForDestination(
                attempt = destRetries + 1,
                maxAttempts = MAX_DESTINATION_RETRIES
            )

            val sttResult = listenViaSttWithHandoff(localeConfig.askDestinationPrompt)
            val intent = classifySttResult(sttResult, IntentContext.DESTINATION_ENTRY)

            when (intent) {
                is VoiceIntent.Cancel, is VoiceIntent.StopNavigation -> {
                    abortToWakeWord(localeConfig.cancelledPrompt, "Cancelled during destination entry")
                    return
                }
                is VoiceIntent.Repeat -> {
                    repeatGuards++
                    if (repeatGuards <= MAX_REPEAT_REPROMPTS) {
                        speakHalfDuplex(localeConfig.askDestinationPrompt)
                        continue
                    } else {
                        destRetries++
                    }
                }
                is VoiceIntent.DestinationText -> {
                    _state.value = VoiceState.ResolvingDestination(intent.destination)
                    val resolved = destinationResolver.resolve(intent.destination)
                    if (resolved == null) {
                        destRetries++
                        if (destRetries < MAX_DESTINATION_RETRIES) {
                            speakHalfDuplex(localeConfig.destinationNotFoundPrompt)
                            continue
                        } else {
                            abortToWakeWord(
                                localeConfig.destinationAbortedPrompt,
                                "Destination not found after $MAX_DESTINATION_RETRIES retries"
                            )
                            return
                        }
                    }

                    when (val outcome = runConfirmationFlow(resolved)) {
                        ConfirmationOutcome.CONFIRMED -> return
                        ConfirmationOutcome.CANCELLED -> return
                        ConfirmationOutcome.ABORTED -> return
                        ConfirmationOutcome.REJECTED_REPROMPT -> {
                            // UC-03 Alt 4a: discard candidate and re-prompt destination with fresh retry budget.
                            destRetries = 0
                            repeatGuards = 0
                            speakHalfDuplex(localeConfig.askDestinationPrompt)
                            continue
                        }
                    }
                }
                else -> {
                    destRetries++
                }
            }

            if (destRetries < MAX_DESTINATION_RETRIES) {
                speakHalfDuplex(localeConfig.repeatDestinationPrompt)
            } else {
                abortToWakeWord(
                    localeConfig.destinationAbortedPrompt,
                    "Destination unclear after $MAX_DESTINATION_RETRIES retries"
                )
                return
            }
        }
    }

    private enum class ConfirmationOutcome {
        CONFIRMED,
        REJECTED_REPROMPT,
        CANCELLED,
        ABORTED
    }

    private suspend fun runConfirmationFlow(resolved: ResolvedDestination): ConfirmationOutcome {
        val confirmPrompt = localeConfig.confirmDestinationPrompt(resolved.displayName)
        speakHalfDuplex(confirmPrompt)

        var confirmRetries = 0
        var repeatGuards = 0

        while (confirmRetries < MAX_CONFIRMATION_RETRIES) {
            _state.value = VoiceState.ConfirmingDestination(
                destinationLabel = resolved.displayName,
                attempt = confirmRetries + 1,
                maxAttempts = MAX_CONFIRMATION_RETRIES
            )

            val sttResult = listenViaSttWithHandoff(localeConfig.confirmDestinationSuffix)
            val intent = classifySttResult(sttResult, IntentContext.CONFIRMATION)

            when (intent) {
                is VoiceIntent.ConfirmYes -> {
                    speakHalfDuplex(localeConfig.destinationConfirmedPrompt)
                    _state.value = VoiceState.ActiveNavigation(resolved.displayName)
                    _events.tryEmit(VoiceControllerEvent.DestinationConfirmed(resolved))
                    resumeWakeWordWithHandoff(WakeWordListeningMode.ACTIVE_SESSION)
                    return ConfirmationOutcome.CONFIRMED
                }
                is VoiceIntent.RejectNo -> {
                    return ConfirmationOutcome.REJECTED_REPROMPT
                }
                is VoiceIntent.Cancel, is VoiceIntent.StopNavigation -> {
                    abortToWakeWord(localeConfig.cancelledPrompt, "Cancelled during confirmation")
                    return ConfirmationOutcome.CANCELLED
                }
                is VoiceIntent.Repeat -> {
                    repeatGuards++
                    if (repeatGuards <= MAX_REPEAT_REPROMPTS) {
                        speakHalfDuplex(confirmPrompt)
                        continue
                    } else {
                        confirmRetries++
                    }
                }
                else -> {
                    confirmRetries++
                }
            }

            if (confirmRetries < MAX_CONFIRMATION_RETRIES) {
                speakHalfDuplex(localeConfig.repeatConfirmationPrompt)
            } else {
                abortToWakeWord(
                    localeConfig.confirmationAbortedPrompt,
                    "Confirmation unclear after $MAX_CONFIRMATION_RETRIES retries"
                )
                return ConfirmationOutcome.ABORTED
            }
        }
        return ConfirmationOutcome.ABORTED
    }

    private fun handleWakeWordEvent(event: WakeWordEvent, scope: CoroutineScope) {
        when (event) {
            is WakeWordEvent.WakeWordDetected -> {
                if (_state.value is VoiceState.ListeningForWakeWord && activeFlowJob?.isActive != true) {
                    activeFlowJob = scope.launch {
                        onWakeWordTriggered()
                    }
                }
            }
            is WakeWordEvent.SessionCommandDetected -> {
                if (_state.value is VoiceState.ActiveNavigation && activeFlowJob?.isActive != true) {
                    val intent = intentClassifier.classify(event.command, IntentContext.ACTIVE_SESSION)
                    _lastTranscript.value = event.command
                    _events.tryEmit(VoiceControllerEvent.TranscriptCaptured(event.command, intent))
                    when (intent) {
                        is VoiceIntent.StopNavigation, is VoiceIntent.Cancel -> {
                            activeFlowJob = scope.launch {
                                stopNavigation("Stopped via offline command '${event.command}'")
                            }
                        }
                        is VoiceIntent.Repeat -> {
                            _events.tryEmit(VoiceControllerEvent.RepeatRequested)
                        }
                        is VoiceIntent.Retry -> {
                            _events.tryEmit(VoiceControllerEvent.RetryRequested)
                        }
                        else -> Unit
                    }
                }
            }
            is WakeWordEvent.Error -> {
                _events.tryEmit(VoiceControllerEvent.Error(event.message))
            }
        }
    }

    private suspend fun completeStopNavigation(reason: String) {
        speakHalfDuplex(localeConfig.navigationStoppedPrompt)
        _events.tryEmit(VoiceControllerEvent.NavigationStopped(reason))
        _state.value = VoiceState.ListeningForWakeWord
        resumeWakeWordWithHandoff(WakeWordListeningMode.WAKE_WORD)
    }

    private suspend fun abortToWakeWord(spokenNotice: String, reason: String) {
        speakHalfDuplex(spokenNotice)
        _events.tryEmit(VoiceControllerEvent.AbortedToIdle(reason))
        _state.value = VoiceState.ListeningForWakeWord
        resumeWakeWordWithHandoff(WakeWordListeningMode.WAKE_WORD)
    }

    /**
     * Strict half-duplex speech helper: guarantees Vosk is paused before speaking and waits
     * until TTS playback completes before returning.
     */
    private suspend fun speakHalfDuplex(text: String) {
        if (wakeWordEngine.isListening.value) {
            wakeWordEngine.pauseListening()
        }
        audioPriorityManager.speakSystemPrompt(text, QueueMode.ADD)
    }

    /**
     * Strict half-duplex STT helper: ensures Vosk is paused and enforces the 150 ms
     * microphone handoff delay before invoking Android `SpeechRecognizer`.
     */
    private suspend fun listenViaSttWithHandoff(promptHint: String?): SttResult {
        if (wakeWordEngine.isListening.value) {
            wakeWordEngine.pauseListening()
        }
        if (micHandoffDelayMs > 0L) {
            delay(micHandoffDelayMs)
        }
        return sttEngine.listenOnce(locale = localeConfig.locale, promptHint = promptHint)
    }

    /**
     * Enforces the 150 ms microphone handoff delay after STT/TTS finishes before re-acquiring
     * the microphone for Vosk wake-word or active-session listening.
     */
    private suspend fun resumeWakeWordWithHandoff(mode: WakeWordListeningMode) {
        if (micHandoffDelayMs > 0L) {
            delay(micHandoffDelayMs)
        }
        wakeWordEngine.switchMode(mode)
        wakeWordEngine.resumeListening()
    }

    private fun classifySttResult(result: SttResult, context: IntentContext): VoiceIntent {
        return when (result) {
            is SttResult.Success -> {
                val intent = intentClassifier.classify(result.transcript, context)
                _lastTranscript.value = result.transcript
                _events.tryEmit(VoiceControllerEvent.TranscriptCaptured(result.transcript, intent))
                intent
            }
            is SttResult.Unclear, is SttResult.Timeout, is SttResult.Error -> {
                _lastTranscript.value = null
                VoiceIntent.Unclear
            }
        }
    }

    companion object {
        const val DEFAULT_MIC_HANDOFF_DELAY_MS: Long = 150L
        const val MAX_DESTINATION_RETRIES: Int = 3
        const val MAX_CONFIRMATION_RETRIES: Int = 2
        const val MAX_STOP_CANCEL_RETRIES: Int = 2
        private const val MAX_REPEAT_REPROMPTS: Int = 2
    }
}
