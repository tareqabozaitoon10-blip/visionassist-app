package com.visionassist.audio

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Android native [TextToSpeech] implementation of [TtsEngine].
 *
 * Features:
 * - Prefers installed offline voice packs for minimal latency (TECH_SPEC Item 4).
 * - Suspends via [UtteranceProgressListener] until completion, interruption, or error.
 * - Supports [QueueMode.FLUSH] preemption and [QueueMode.ADD] sequential queueing.
 * - Never writes synthesized audio to disk (NFR-05).
 */
class AndroidTtsEngine(
    private val context: Context
) : TtsEngine {

    private data class PendingUtterance(
        val deferred: CompletableDeferred<TtsResult>,
        val onFailure: ((String) -> Unit)?
    )

    private val initMutex = Mutex()
    private val pendingUtterances = ConcurrentHashMap<String, PendingUtterance>()

    @Volatile
    private var tts: TextToSpeech? = null

    private val _isReady = MutableStateFlow(false)
    override val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    override suspend fun initialize(locale: Locale): Boolean = initMutex.withLock {
        if (_isReady.value && tts != null) {
            configureLocaleAndVoice(tts!!, locale)
            return@withLock true
        }

        val appContext = context.applicationContext
        val initialized = suspendCancellableCoroutine<Boolean> { continuation ->
            var engineRef: TextToSpeech? = null
            engineRef = TextToSpeech(appContext) { status ->
                val engine = engineRef
                if (status == TextToSpeech.SUCCESS && engine != null) {
                    val localeOk = configureLocaleAndVoice(engine, locale)
                    attachProgressListener(engine)
                    tts = engine
                    _isReady.value = localeOk
                    if (continuation.isActive) continuation.resume(localeOk)
                } else {
                    _isReady.value = false
                    engine?.shutdown()
                    if (continuation.isActive) continuation.resume(false)
                }
            }

            continuation.invokeOnCancellation {
                engineRef?.shutdown()
                if (tts === engineRef) {
                    tts = null
                    _isReady.value = false
                }
            }
        }
        initialized
    }

    override suspend fun speakAndAwait(
        text: String,
        queueMode: QueueMode,
        onFailure: ((String) -> Unit)?
    ): TtsResult {
        val engine = tts
        if (!_isReady.value || engine == null) {
            val reason = "TextToSpeech engine is not initialized"
            onFailure?.invoke(reason)
            return TtsResult.Failure(reason)
        }

        if (text.isBlank()) {
            return TtsResult.Success
        }

        val utteranceId = "va-${UUID.randomUUID()}"
        val deferred = CompletableDeferred<TtsResult>()

        // When flushing, resolve previously pending utterances as Interrupted immediately
        // so callers on OEM TTS engines (e.g., Samsung TTS) never hang if onStop is omitted.
        if (queueMode == QueueMode.FLUSH) {
            completeAllPending(TtsResult.Interrupted)
        }

        pendingUtterances[utteranceId] = PendingUtterance(deferred, onFailure)

        val androidQueueMode = when (queueMode) {
            QueueMode.FLUSH -> TextToSpeech.QUEUE_FLUSH
            QueueMode.ADD -> TextToSpeech.QUEUE_ADD
        }

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }

        val dispatchStatus = try {
            engine.speak(text, androidQueueMode, params, utteranceId)
        } catch (t: Throwable) {
            pendingUtterances.remove(utteranceId)
            updateSpeakingFlag()
            val reason = "TextToSpeech speak threw exception: ${t.message}"
            onFailure?.invoke(reason)
            return TtsResult.Failure(reason)
        }

        if (dispatchStatus != TextToSpeech.SUCCESS) {
            pendingUtterances.remove(utteranceId)
            updateSpeakingFlag()
            val reason = "TextToSpeech.speak failed with status=$dispatchStatus"
            onFailure?.invoke(reason)
            return TtsResult.Failure(reason, dispatchStatus)
        }

        _isSpeaking.value = true
        return try {
            deferred.await()
        } finally {
            pendingUtterances.remove(utteranceId)
            updateSpeakingFlag()
        }
    }

    override fun stop() {
        try {
            tts?.stop()
        } catch (_: Throwable) {
            // Safe ignore during teardown
        }
        completeAllPending(TtsResult.Interrupted)
        _isSpeaking.value = false
    }

    override fun shutdown() {
        stop()
        try {
            tts?.setOnUtteranceProgressListener(null)
            tts?.shutdown()
        } catch (_: Throwable) {
            // Safe ignore during teardown
        }
        tts = null
        _isReady.value = false
        _isSpeaking.value = false
    }

    private fun configureLocaleAndVoice(engine: TextToSpeech, locale: Locale): Boolean {
        val result = engine.setLanguage(locale)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            return false
        }

        // Prefer offline voice pack matching the active locale to minimize latency (TECH_SPEC Item 4).
        try {
            val offlineVoice = engine.voices
                ?.asSequence()
                ?.filter { voice ->
                    !voice.isNetworkConnectionRequired &&
                        voice.locale.language.equals(locale.language, ignoreCase = true)
                }
                ?.sortedByDescending { voice ->
                    voice.locale.country.equals(locale.country, ignoreCase = true)
                }
                ?.firstOrNull()

            if (offlineVoice != null) {
                engine.voice = offlineVoice
            }
        } catch (_: Throwable) {
            // Fall back to default engine voice for the locale.
        }
        return true
    }

    private fun attachProgressListener(engine: TextToSpeech) {
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _isSpeaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == null) return
                pendingUtterances.remove(utteranceId)?.deferred?.complete(TtsResult.Success)
                updateSpeakingFlag()
            }

            @Deprecated("Deprecated in Android API, retained for legacy TTS engines")
            override fun onError(utteranceId: String?) {
                handleUtteranceError(utteranceId, TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                handleUtteranceError(utteranceId, errorCode)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == null) return
                val result = if (interrupted) TtsResult.Interrupted else TtsResult.Success
                pendingUtterances.remove(utteranceId)?.deferred?.complete(result)
                updateSpeakingFlag()
            }
        })
    }

    private fun handleUtteranceError(utteranceId: String?, errorCode: Int) {
        val reason = "TextToSpeech utterance error (code=$errorCode)"
        if (utteranceId != null) {
            val entry = pendingUtterances.remove(utteranceId)
            entry?.onFailure?.invoke(reason)
            entry?.deferred?.complete(TtsResult.Failure(reason, errorCode))
        }
        updateSpeakingFlag()
    }

    private fun completeAllPending(result: TtsResult) {
        val keys = pendingUtterances.keys.toList()
        for (key in keys) {
            pendingUtterances.remove(key)?.deferred?.complete(result)
        }
        updateSpeakingFlag()
    }

    private fun updateSpeakingFlag() {
        _isSpeaking.value = pendingUtterances.isNotEmpty()
    }
}
