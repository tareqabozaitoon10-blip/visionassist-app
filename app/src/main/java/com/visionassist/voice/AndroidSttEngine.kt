package com.visionassist.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Android native [SpeechRecognizer] wrapper executing strictly on [mainDispatcher] (`Dispatchers.Main`).
 *
 * Maps Android recognition callbacks into sealed [SttResult] (`Success`, `Unclear`, `Timeout`, `Error`)
 * and guarantees clean teardown on timeout or coroutine cancellation without persisting any audio
 * or text to disk (NFR-05).
 */
class AndroidSttEngine(
    private val context: Context,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : SttEngine {

    private val listenMutex = Mutex()

    @Volatile
    private var activeRecognizer: SpeechRecognizer? = null

    @Volatile
    private var activeDeferred: CompletableDeferred<SttResult>? = null

    override suspend fun listenOnce(
        locale: Locale,
        promptHint: String?,
        timeoutMs: Long
    ): SttResult = listenMutex.withLock {
        val resultDeferred = CompletableDeferred<SttResult>()
        activeDeferred = resultDeferred

        val created = withContext(mainDispatcher) {
            if (!SpeechRecognizer.isRecognitionAvailable(context.applicationContext)) {
                resultDeferred.complete(
                    SttResult.Error(
                        SpeechRecognizer.ERROR_CLIENT,
                        "Android SpeechRecognizer service is not available on this device"
                    )
                )
                return@withContext false
            }

            destroyRecognizerOnMain()

            val recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            activeRecognizer = recognizer
            recognizer.setRecognitionListener(createRecognitionListener(resultDeferred))

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, locale.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
                if (!promptHint.isNullOrBlank()) {
                    putExtra(RecognizerIntent.EXTRA_PROMPT, promptHint)
                }
            }

            try {
                recognizer.startListening(intent)
                true
            } catch (t: Throwable) {
                destroyRecognizerOnMain()
                resultDeferred.complete(
                    SttResult.Error(
                        SpeechRecognizer.ERROR_CLIENT,
                        "Failed to start SpeechRecognizer: ${t.message}"
                    )
                )
                false
            }
        }

        if (!created) {
            activeDeferred = null
            return@withLock resultDeferred.await()
        }

        return@withLock try {
            withTimeoutOrNull(timeoutMs) {
                resultDeferred.await()
            } ?: SttResult.Timeout
        } finally {
            activeDeferred = null
            withContext(mainDispatcher) {
                destroyRecognizerOnMain()
            }
        }
    }

    override fun cancel() {
        activeDeferred?.complete(SttResult.Unclear)
        val recognizer = activeRecognizer
        if (recognizer != null) {
            try {
                recognizer.cancel()
            } catch (_: Throwable) {
                // Safe ignore if called outside main thread during teardown
            }
        }
    }

    override fun destroy() {
        activeDeferred?.complete(SttResult.Unclear)
        activeDeferred = null
        val recognizer = activeRecognizer
        activeRecognizer = null
        if (recognizer != null) {
            try {
                recognizer.cancel()
                recognizer.destroy()
            } catch (_: Throwable) {
                // Safe teardown
            }
        }
    }

    private fun destroyRecognizerOnMain() {
        val recognizer = activeRecognizer
        activeRecognizer = null
        if (recognizer != null) {
            try {
                recognizer.setRecognitionListener(null)
                recognizer.cancel()
                recognizer.destroy()
            } catch (_: Throwable) {
                // Safe teardown
            }
        }
    }

    private fun createRecognitionListener(
        deferred: CompletableDeferred<SttResult>
    ): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onResults(results: Bundle?) {
            val matches = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()

            if (matches.isEmpty()) {
                deferred.complete(SttResult.Unclear)
            } else {
                deferred.complete(
                    SttResult.Success(
                        transcript = matches.first(),
                        alternatives = matches.drop(1)
                    )
                )
            }
        }

        override fun onError(error: Int) {
            val mapped = when (error) {
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> SttResult.Timeout
                SpeechRecognizer.ERROR_NO_MATCH -> SttResult.Unclear
                else -> SttResult.Error(error, describeErrorCode(error))
            }
            deferred.complete(mapped)
        }
    }

    companion object {
        internal fun describeErrorCode(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_CLIENT -> "Client-side recognition error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Insufficient audio permissions"
            SpeechRecognizer.ERROR_NETWORK -> "Network error during speech recognition"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout during speech recognition"
            SpeechRecognizer.ERROR_NO_MATCH -> "No speech match"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "SpeechRecognizer service is busy"
            SpeechRecognizer.ERROR_SERVER -> "Speech recognition server error"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech input detected"
            else -> "Speech recognition error (code=$code)"
        }
    }
}
