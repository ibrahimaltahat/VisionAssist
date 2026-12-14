package com.visionassist.ai.voice

import android.content.Context
import com.visionassist.ai.BuildConfig
import com.visionassist.ai.core.VoiceLocaleConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fully offline Vosk wake-word and active-session command listener (FR-01, FR-14, TECH_SPEC Item 3).
 *
 * - Passive wake-word grammar: ["hey vision", "[unk]"] (UC-01 Alt 2a ignores [unk]).
 * - Active session grammar: ["stop navigation", "cancel", "retry", "repeat", "[unk]"] (UC-09).
 * - Strictly stops and shuts down SpeechService (releasing AudioRecord) on stopListening()
 *   so Android SpeechRecognizer never experiences microphone lock conflicts.
 */
class VoskWakeWordEngine(
    private val context: Context,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val intentClassifier: IntentClassifier = IntentClassifier(localeConfig)
) : WakeWordPort {

    private val lock = Any()

    @Volatile
    private var model: Model? = null

    @Volatile
    private var speechService: SpeechService? = null

    @Volatile
    private var recognizer: Recognizer? = null

    @Volatile
    private var activeMode: VoskGrammarMode? = null

    private val listeningFlag = AtomicBoolean(false)

    override val isInitialized: Boolean
        get() = model != null

    override val isListening: Boolean
        get() = listeningFlag.get()

    override val currentMode: VoskGrammarMode?
        get() = activeMode

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        if (model != null) {
            return@withContext true
        }
        try {
            LibVosk.setLogLevel(if (BuildConfig.DEBUG) LogLevel.INFO else LogLevel.WARNINGS)
            val modelDir = VoskModelAssetExtractor.ensureExtracted(context.applicationContext)
            val loaded = Model(modelDir.absolutePath)
            synchronized(lock) {
                if (model == null) {
                    model = loaded
                } else {
                    loaded.close()
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun startListening(mode: VoskGrammarMode, listener: WakeWordListener): Boolean {
        synchronized(lock) {
            val loadedModel = model ?: return false
            stopListeningLocked()

            return try {
                val grammarJson = buildGrammarJson(grammarWordsFor(mode))
                val rec = Recognizer(loadedModel, SAMPLE_RATE_HZ, grammarJson)
                val service = SpeechService(rec, SAMPLE_RATE_HZ)
                val wakeTriggeredInSession = AtomicBoolean(false)

                val internalListener = object : RecognitionListener {
                    override fun onPartialResult(hypothesis: String?) {
                        if (hypothesis.isNullOrBlank()) return
                        if (mode == VoskGrammarMode.PASSIVE_WAKE_WORD &&
                            intentClassifier.isWakeWord(hypothesis) &&
                            wakeTriggeredInSession.compareAndSet(false, true)
                        ) {
                            listener.onPhraseRecognized(intentClassifier.extractVoskText(hypothesis))
                        }
                    }

                    override fun onResult(hypothesis: String?) {
                        handleFinalizedHypothesis(hypothesis, mode, wakeTriggeredInSession, listener)
                    }

                    override fun onFinalResult(hypothesis: String?) {
                        handleFinalizedHypothesis(hypothesis, mode, wakeTriggeredInSession, listener)
                    }

                    override fun onError(exception: Exception?) {
                        listeningFlag.set(false)
                        listener.onEngineError(
                            exception?.message ?: exception?.javaClass?.simpleName ?: "Vosk error"
                        )
                    }

                    override fun onTimeout() {
                        // Continuous listening; no action required.
                    }
                }

                recognizer = rec
                speechService = service
                activeMode = mode
                val started = service.startListening(internalListener)
                listeningFlag.set(started)
                if (!started) {
                    stopListeningLocked()
                }
                started
            } catch (t: Throwable) {
                stopListeningLocked()
                listener.onEngineError(t.message ?: t::class.java.simpleName)
                false
            }
        }
    }

    private fun handleFinalizedHypothesis(
        hypothesis: String?,
        mode: VoskGrammarMode,
        wakeTriggeredInSession: AtomicBoolean,
        listener: WakeWordListener
    ) {
        if (hypothesis.isNullOrBlank()) return
        if (intentClassifier.isUnknownOrBlank(hypothesis)) {
            // UC-01 Alt 2a: ignore [unk] / false triggers silently.
            return
        }
        val text = intentClassifier.extractVoskText(hypothesis)
        if (text.isBlank()) return

        if (mode == VoskGrammarMode.PASSIVE_WAKE_WORD) {
            if (intentClassifier.isWakeWord(text) && wakeTriggeredInSession.compareAndSet(false, true)) {
                listener.onPhraseRecognized(text)
            }
        } else {
            listener.onPhraseRecognized(text)
        }
    }

    override fun stopListening() {
        synchronized(lock) {
            stopListeningLocked()
        }
    }

    private fun stopListeningLocked() {
        listeningFlag.set(false)
        activeMode = null
        val service = speechService
        speechService = null
        try {
            service?.stop()
        } catch (_: Exception) {
            // Safe cleanup.
        }
        try {
            service?.shutdown()
        } catch (_: Exception) {
            // Ensures AudioRecord is fully released before Android SpeechRecognizer opens.
        }

        val rec = recognizer
        recognizer = null
        try {
            rec?.close()
        } catch (_: Exception) {
            // Safe cleanup.
        }
    }

    override fun shutdown() {
        synchronized(lock) {
            stopListeningLocked()
            val loadedModel = model
            model = null
            try {
                loadedModel?.close()
            } catch (_: Exception) {
                // Safe cleanup.
            }
        }
    }

    internal fun grammarWordsFor(mode: VoskGrammarMode): List<String> = when (mode) {
        VoskGrammarMode.PASSIVE_WAKE_WORD -> localeConfig.passiveWakeWordGrammar
        VoskGrammarMode.ACTIVE_SESSION_COMMANDS -> localeConfig.activeCommandGrammar
        VoskGrammarMode.OUTAGE_RECOVERY -> localeConfig.outageRecoveryGrammar
        VoskGrammarMode.FAULT_RECOVERY -> localeConfig.faultRecoveryGrammar
    }

    companion object {
        const val SAMPLE_RATE_HZ: Float = 16_000.0f

        internal fun buildGrammarJson(phrases: List<String>): String {
            return phrases.joinToString(separator = ", ", prefix = "[", postfix = "]") { phrase ->
                val escaped = phrase.replace("\\", "\\\\").replace("\"", "\\\"")
                "\"$escaped\""
            }
        }
    }
}
