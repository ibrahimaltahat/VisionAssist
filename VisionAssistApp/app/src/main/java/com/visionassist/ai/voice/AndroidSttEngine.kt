package com.visionassist.ai.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Android native SpeechRecognizer adapter (FR-02, FR-04, UC-02, UC-03, TECH_SPEC Item 4).
 * Always executes on Main thread and guarantees teardown on completion, error, timeout, or cancel.
 */
class AndroidSttEngine(
    private val context: Context
) : SttPort {

    @Volatile
    private var activeRecognizer: SpeechRecognizer? = null

    override fun isAvailable(): Boolean {
        return try {
            SpeechRecognizer.isRecognitionAvailable(context.applicationContext)
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun listenOnce(locale: Locale, timeoutMs: Long): SttResult {
        if (!isAvailable()) {
            return SttResult.Error(
                errorCode = SpeechRecognizer.ERROR_CLIENT,
                message = "Android SpeechRecognizer service unavailable on device."
            )
        }

        val result = withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main.immediate) {
                listenOnMainThread(locale)
            }
        }

        if (result == null) {
            withContext(Dispatchers.Main.immediate) {
                destroyActiveRecognizer()
            }
            return SttResult.NoMatchOrTimeout
        }
        return result
    }

    private suspend fun listenOnMainThread(locale: Locale): SttResult =
        suspendCancellableCoroutine { continuation ->
            destroyActiveRecognizer()

            val finished = AtomicBoolean(false)
            val recognizer = try {
                SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            } catch (e: Exception) {
                if (finished.compareAndSet(false, true)) {
                    continuation.resume(
                        SttResult.Error(
                            errorCode = SpeechRecognizer.ERROR_CLIENT,
                            message = e.message ?: "Failed to create SpeechRecognizer"
                        )
                    )
                }
                return@suspendCancellableCoroutine
            }

            activeRecognizer = recognizer

            fun finish(result: SttResult) {
                if (finished.compareAndSet(false, true)) {
                    destroyRecognizer(recognizer)
                    if (activeRecognizer === recognizer) {
                        activeRecognizer = null
                    }
                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }
            }

            recognizer.setRecognitionListener(
                object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit

                    override fun onError(error: Int) {
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                finish(SttResult.NoMatchOrTimeout)
                            }
                            else -> {
                                finish(SttResult.Error(error, describeSttError(error)))
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            .orEmpty()
                        val cleaned = matches
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct()
                        if (cleaned.isNotEmpty()) {
                            finish(
                                SttResult.Success(
                                    transcript = cleaned.first(),
                                    alternatives = cleaned.drop(1)
                                )
                            )
                        } else {
                            finish(SttResult.NoMatchOrTimeout)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                }
            )

            continuation.invokeOnCancellation {
                if (finished.compareAndSet(false, true)) {
                    destroyRecognizer(recognizer)
                    if (activeRecognizer === recognizer) {
                        activeRecognizer = null
                    }
                }
            }

            val languageTag = locale.toLanguageTag()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }

            try {
                recognizer.startListening(intent)
            } catch (e: Exception) {
                finish(
                    SttResult.Error(
                        errorCode = SpeechRecognizer.ERROR_CLIENT,
                        message = e.message ?: "SpeechRecognizer startListening failed"
                    )
                )
            }
        }

    override fun cancel() {
        runOnMainThread {
            val current = activeRecognizer ?: return@runOnMainThread
            try {
                current.cancel()
            } catch (_: Exception) {
                // Safe cancel during teardown.
            }
        }
    }

    override fun shutdown() {
        runOnMainThread {
            destroyActiveRecognizer()
        }
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            Handler(Looper.getMainLooper()).post(block)
        }
    }

    private fun destroyActiveRecognizer() {
        val current = activeRecognizer
        activeRecognizer = null
        if (current != null) {
            destroyRecognizer(current)
        }
    }

    private fun destroyRecognizer(recognizer: SpeechRecognizer) {
        try {
            recognizer.cancel()
        } catch (_: Exception) {
            // Safe cleanup.
        }
        try {
            recognizer.destroy()
        } catch (_: Exception) {
            // Safe cleanup.
        }
    }

    companion object {
        private fun describeSttError(errorCode: Int): String = when (errorCode) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_CLIENT -> "Client side error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Insufficient audio permissions"
            SpeechRecognizer.ERROR_NETWORK -> "Network error"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "No speech match"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy"
            SpeechRecognizer.ERROR_SERVER -> "Server error"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech input timeout"
            else -> "SpeechRecognizer error ($errorCode)"
        }
    }
}
