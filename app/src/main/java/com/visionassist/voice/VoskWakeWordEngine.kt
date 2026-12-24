package com.visionassist.voice

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Offline Vosk [WakeWordEngine] backed by bundled `assets/model-en-us` (TECH_SPEC Item 3).
 *
 * Key properties:
 * - Strictly grammar-constrained:
 *   - Passive mode: `["hey vision", "[unk]"]`
 *   - Active session mode: `["stop navigation", "cancel", "retry", "repeat", "[unk]"]`
 * - Ignores `[unk]` and empty recognitions silently (UC-01 Alt 2a).
 * - [pauseListening] fully stops and shuts down [SpeechService] so `AudioRecord` is genuinely
 *   released before TTS playback or Android `SpeechRecognizer` dictation.
 * - Zero user audio or transcripts are ever written to disk (NFR-05).
 */
class VoskWakeWordEngine(
    private val context: Context,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.englishDefault(),
    private val modelAssetPath: String = DEFAULT_MODEL_ASSET_PATH,
    private val sampleRateHz: Float = DEFAULT_SAMPLE_RATE_HZ,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : WakeWordEngine {

    private val stateMutex = Mutex()

    @Volatile
    private var model: Model? = null

    @Volatile
    private var speechService: SpeechService? = null

    @Volatile
    private var recognizer: Recognizer? = null

    @Volatile
    private var lastEmittedPhrase: String = ""

    @Volatile
    private var lastEmittedTimeMs: Long = 0L

    private val _events = MutableSharedFlow<WakeWordEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<WakeWordEvent> = _events.asSharedFlow()

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isModelLoaded = MutableStateFlow(false)
    override val isModelLoaded: StateFlow<Boolean> = _isModelLoaded.asStateFlow()

    private val _activeMode = MutableStateFlow(WakeWordListeningMode.WAKE_WORD)
    override val activeMode: StateFlow<WakeWordListeningMode> = _activeMode.asStateFlow()

    override suspend fun initialize(): Boolean = stateMutex.withLock {
        if (_isModelLoaded.value && model != null) {
            return@withLock true
        }

        withContext(ioDispatcher) {
            try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                val unpackedModel = unpackModelFromAssets()
                model = unpackedModel
                _isModelLoaded.value = true
                true
            } catch (t: Throwable) {
                _isModelLoaded.value = false
                _events.tryEmit(WakeWordEvent.Error("Failed to load offline Vosk model", t))
                false
            }
        }
    }

    override suspend fun startListening(mode: WakeWordListeningMode) = stateMutex.withLock {
        _activeMode.value = mode
        startAudioCaptureLocked(mode)
    }

    override suspend fun pauseListening() = stateMutex.withLock {
        stopAudioCaptureLocked()
    }

    override suspend fun resumeListening() = stateMutex.withLock {
        if (!_isListening.value) {
            startAudioCaptureLocked(_activeMode.value)
        }
    }

    override suspend fun switchMode(mode: WakeWordListeningMode) = stateMutex.withLock {
        val wasListening = _isListening.value
        _activeMode.value = mode
        if (wasListening) {
            stopAudioCaptureLocked()
            startAudioCaptureLocked(mode)
        }
    }

    override fun release() {
        stopAudioCaptureLocked()
        try {
            model?.close()
        } catch (_: Throwable) {
            // Safe teardown
        }
        model = null
        _isModelLoaded.value = false
    }

    private suspend fun startAudioCaptureLocked(mode: WakeWordListeningMode) {
        val loadedModel = model ?: run {
            _events.tryEmit(WakeWordEvent.Error("Cannot start wake-word listening before model is loaded"))
            return
        }

        // Release any existing AudioRecord handle before opening a new one.
        stopAudioCaptureLocked()

        val grammarJson = when (mode) {
            WakeWordListeningMode.WAKE_WORD -> localeConfig.wakeWordGrammarJson()
            WakeWordListeningMode.ACTIVE_SESSION -> localeConfig.activeSessionGrammarJson()
        }

        withContext(ioDispatcher) {
            try {
                val newRecognizer = Recognizer(loadedModel, sampleRateHz, grammarJson)
                val newService = SpeechService(newRecognizer, sampleRateHz)
                recognizer = newRecognizer
                speechService = newService

                val started = newService.startListening(createRecognitionListener(mode))
                _isListening.value = started
                if (!started) {
                    stopAudioCaptureLocked()
                    _events.tryEmit(WakeWordEvent.Error("Vosk SpeechService failed to start microphone capture"))
                }
            } catch (e: IOException) {
                stopAudioCaptureLocked()
                _events.tryEmit(WakeWordEvent.Error("Microphone unavailable for Vosk wake-word", e))
            } catch (t: Throwable) {
                stopAudioCaptureLocked()
                _events.tryEmit(WakeWordEvent.Error("Unexpected Vosk startup failure", t))
            }
        }
    }

    private fun stopAudioCaptureLocked() {
        try {
            speechService?.stop()
        } catch (_: Throwable) {
            // Safe teardown
        }
        try {
            speechService?.shutdown()
        } catch (_: Throwable) {
            // Safe teardown
        }
        speechService = null

        try {
            recognizer?.close()
        } catch (_: Throwable) {
            // Safe teardown
        }
        recognizer = null
        _isListening.value = false
    }

    private fun createRecognitionListener(mode: WakeWordListeningMode): RecognitionListener {
        return object : RecognitionListener {
            override fun onPartialResult(hypothesis: String?) {
                val text = extractField(hypothesis, "partial")
                handleRecognizedText(text, mode)
            }

            override fun onResult(hypothesis: String?) {
                val text = extractField(hypothesis, "text")
                handleRecognizedText(text, mode)
            }

            override fun onFinalResult(hypothesis: String?) {
                val text = extractField(hypothesis, "text")
                handleRecognizedText(text, mode)
            }

            override fun onError(exception: Exception?) {
                _isListening.value = false
                _events.tryEmit(
                    WakeWordEvent.Error(
                        exception?.message ?: "Vosk recognition error",
                        exception
                    )
                )
            }

            override fun onTimeout() {
                // Continuous passive listening does not treat silence as a fatal error.
            }
        }
    }

    private fun handleRecognizedText(rawText: String, mode: WakeWordListeningMode) {
        val normalized = rawText.trim().lowercase(Locale.US)
        if (normalized.isEmpty() || normalized == localeConfig.unknownToken) {
            // Ignore [unk] and false triggers silently (UC-01 Alt 2a).
            return
        }

        val allowedPhrases = when (mode) {
            WakeWordListeningMode.WAKE_WORD -> localeConfig.wakeWordPhrases
            WakeWordListeningMode.ACTIVE_SESSION -> localeConfig.activeSessionPhrases
        }.map { it.trim().lowercase(Locale.US) }

        val matchedPhrase = allowedPhrases.firstOrNull { phrase ->
            normalized == phrase || containsWholePhrase(normalized, phrase)
        } ?: return

        val now = clockMs()
        if (matchedPhrase == lastEmittedPhrase && (now - lastEmittedTimeMs) < debounceMs) {
            return
        }
        lastEmittedPhrase = matchedPhrase
        lastEmittedTimeMs = now

        when (mode) {
            WakeWordListeningMode.WAKE_WORD -> {
                _events.tryEmit(WakeWordEvent.WakeWordDetected(matchedPhrase))
            }
            WakeWordListeningMode.ACTIVE_SESSION -> {
                _events.tryEmit(WakeWordEvent.SessionCommandDetected(matchedPhrase))
            }
        }
    }

    private suspend fun unpackModelFromAssets(): Model = suspendCancellableCoroutine { continuation ->
        StorageService.unpack(
            context.applicationContext,
            modelAssetPath,
            modelAssetPath,
            { loadedModel ->
                if (continuation.isActive) {
                    continuation.resume(loadedModel)
                } else {
                    loadedModel.close()
                }
            },
            { ioException ->
                if (continuation.isActive) {
                    continuation.cancel(ioException)
                }
            }
        )
    }

    companion object {
        const val DEFAULT_MODEL_ASSET_PATH: String = "model-en-us"
        const val DEFAULT_SAMPLE_RATE_HZ: Float = 16_000.0f
        const val DEFAULT_DEBOUNCE_MS: Long = 1_000L

        internal fun extractField(jsonPayload: String?, fieldName: String): String {
            if (jsonPayload.isNullOrBlank()) return ""
            return try {
                JSONObject(jsonPayload).optString(fieldName, "").trim()
            } catch (_: Throwable) {
                ""
            }
        }

        internal fun containsWholePhrase(text: String, phrase: String): Boolean {
            if (phrase.isBlank()) return false
            val regex = Regex("(^|\\s)${Regex.escape(phrase)}(\\s|$)")
            return regex.containsMatchIn(text)
        }
    }
}
