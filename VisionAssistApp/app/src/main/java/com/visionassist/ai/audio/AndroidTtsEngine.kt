package com.visionassist.ai.audio

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android TextToSpeech adapter implementing TtsPort (TECH_SPEC Item 4, FR-03, FR-13).
 * Prefers an offline voice matching activeLocale when installed on device for minimal latency.
 */
class AndroidTtsEngine(
    private val context: Context
) : TtsPort {

    private val lock = Any()
    private val readyFlag = AtomicBoolean(false)

    @Volatile
    private var listener: TtsUtteranceListener? = null

    private var tts: TextToSpeech? = null
    private var initGeneration: Long = 0L
    private var initializing: Boolean = false
    private var shutdownRequested: Boolean = false
    private var googleFallbackAttempted: Boolean = false

    override val isReady: Boolean
        get() = readyFlag.get()

    override fun setListener(listener: TtsUtteranceListener?) {
        this.listener = listener
    }

    override fun initialize(locale: Locale, onReady: (Boolean) -> Unit) {
        val existingReady: Boolean? = synchronized(lock) {
            if (tts != null || initializing) {
                readyFlag.get()
            } else {
                shutdownRequested = false
                googleFallbackAttempted = false
                initializing = true
                null
            }
        }
        if (existingReady != null) {
            onReady(existingReady)
            return
        }

        startEngineInit(
            locale = locale,
            enginePackage = null,
            onReady = onReady
        )
    }

    private fun startEngineInit(
        locale: Locale,
        enginePackage: String?,
        onReady: (Boolean) -> Unit
    ) {
        var createdEngine: TextToSpeech? = null
        var deferredStatus: Int? = null
        var attemptGeneration = 0L
        var abortedDueToShutdown = false
        var shouldFallbackNow = false

        synchronized(lock) {
            if (shutdownRequested) {
                readyFlag.set(false)
                initializing = false
                abortedDueToShutdown = true
                return@synchronized
            }

            attemptGeneration = ++initGeneration
            var initFinished = false
            var syncStatus: Int? = null

            val initListener = TextToSpeech.OnInitListener { status ->
                val shouldHandleNow = synchronized(lock) {
                    if (initFinished) {
                        true
                    } else {
                        syncStatus = status
                        false
                    }
                }
                if (shouldHandleNow) {
                    handleInitStatus(
                        engine = createdEngine,
                        attemptGeneration = attemptGeneration,
                        status = status,
                        locale = locale,
                        onReady = onReady
                    )
                }
            }

            createdEngine = try {
                if (enginePackage == null) {
                    TextToSpeech(context.applicationContext, initListener)
                } else {
                    TextToSpeech(context.applicationContext, initListener, enginePackage)
                }
            } catch (_: Exception) {
                null
            }

            initFinished = true
            if (createdEngine != null) {
                tts = createdEngine
                deferredStatus = syncStatus
            } else {
                readyFlag.set(false)
                tts = null
                if (!googleFallbackAttempted) {
                    googleFallbackAttempted = true
                    shouldFallbackNow = true
                } else {
                    initializing = false
                }
            }
        }

        if (abortedDueToShutdown) {
            onReady(false)
            return
        }

        if (createdEngine == null) {
            if (shouldFallbackNow) {
                startEngineInit(
                    locale = locale,
                    enginePackage = GOOGLE_TTS_ENGINE_PACKAGE,
                    onReady = onReady
                )
            } else {
                onReady(false)
            }
            return
        }

        val sync = deferredStatus
        if (sync != null) {
            handleInitStatus(
                engine = createdEngine,
                attemptGeneration = attemptGeneration,
                status = sync,
                locale = locale,
                onReady = onReady
            )
        }
    }

    private fun handleInitStatus(
        engine: TextToSpeech?,
        attemptGeneration: Long,
        status: Int,
        locale: Locale,
        onReady: (Boolean) -> Unit
    ) {
        val activeEngine = synchronized(lock) {
            if (shutdownRequested || attemptGeneration != initGeneration || engine == null || tts !== engine) {
                null
            } else {
                engine
            }
        }
        if (activeEngine == null) {
            val shouldShutdownOrphan = synchronized(lock) { engine != null && tts !== engine }
            if (shouldShutdownOrphan) {
                safeShutdownEngine(engine)
            }
            return
        }

        if (status != TextToSpeech.SUCCESS) {
            failAndMaybeFallback(activeEngine, attemptGeneration, locale, onReady)
            return
        }

        try {
            val resolvedLocale = resolveSupportedLocale(activeEngine, locale)
            if (resolvedLocale == null) {
                failAndMaybeFallback(activeEngine, attemptGeneration, locale, onReady)
                return
            }

            selectOfflineVoiceIfAvailable(activeEngine, resolvedLocale)
            activeEngine.setOnUtteranceProgressListener(
                object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId != null) {
                            listener?.onStart(utteranceId)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != null) {
                            listener?.onDone(utteranceId)
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId != null) {
                            listener?.onError(utteranceId, "Android TTS error code $errorCode")
                        }
                    }

                    @Deprecated("Deprecated in Android API", ReplaceWith("onError(utteranceId, errorCode)"))
                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null) {
                            listener?.onError(utteranceId, "Android TTS utterance error")
                        }
                    }
                }
            )

            val activated = synchronized(lock) {
                if (shutdownRequested || attemptGeneration != initGeneration || tts !== activeEngine) {
                    false
                } else {
                    readyFlag.set(true)
                    initializing = false
                    true
                }
            }
            if (activated) {
                onReady(true)
            } else {
                safeShutdownEngine(activeEngine)
                onReady(false)
            }
        } catch (_: Exception) {
            failAndMaybeFallback(activeEngine, attemptGeneration, locale, onReady)
        }
    }

    private fun resolveSupportedLocale(engine: TextToSpeech, requested: Locale): Locale? {
        for (candidate in buildTtsLocaleFallbackChain(requested)) {
            val langStatus = engine.setLanguage(candidate)
            if (langStatus != TextToSpeech.LANG_MISSING_DATA &&
                langStatus != TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return candidate
            }
        }
        return null
    }

    private fun failAndMaybeFallback(
        failedEngine: TextToSpeech,
        attemptGeneration: Long,
        locale: Locale,
        onReady: (Boolean) -> Unit
    ) {
        var shouldFallback = false
        var shouldReportFailure = false

        synchronized(lock) {
            if (tts === failedEngine) {
                readyFlag.set(false)
                tts = null
            }
            if (!shutdownRequested && attemptGeneration == initGeneration) {
                if (!googleFallbackAttempted) {
                    googleFallbackAttempted = true
                    shouldFallback = true
                } else {
                    initializing = false
                    shouldReportFailure = true
                }
            }
        }

        safeShutdownEngine(failedEngine)

        if (shouldFallback) {
            startEngineInit(
                locale = locale,
                enginePackage = GOOGLE_TTS_ENGINE_PACKAGE,
                onReady = onReady
            )
        } else if (shouldReportFailure) {
            onReady(false)
        }
    }

    private fun selectOfflineVoiceIfAvailable(engine: TextToSpeech, locale: Locale) {
        val voices = try {
            engine.voices
        } catch (_: Exception) {
            null
        } ?: return

        val offlineVoice = voices
            .filter { voice ->
                !voice.isNetworkConnectionRequired &&
                    voice.locale != null &&
                    voice.locale.language.equals(locale.language, ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<Voice> {
                    it.locale.country.equals(locale.country, ignoreCase = true)
                }.thenByDescending {
                    it.quality >= Voice.QUALITY_NORMAL
                }.thenBy {
                    it.latency
                }
            )
            .firstOrNull()

        if (offlineVoice != null) {
            try {
                engine.voice = offlineVoice
            } catch (_: Exception) {
                // Keep default locale voice if selecting specific offline voice fails.
            }
        }
    }

    override fun speak(text: String, queueMode: TtsQueueMode, utteranceId: String): Boolean {
        val engine = synchronized(lock) { tts }
        if (!readyFlag.get() || engine == null) {
            return false
        }
        val androidMode = when (queueMode) {
            TtsQueueMode.FLUSH -> TextToSpeech.QUEUE_FLUSH
            TtsQueueMode.ADD -> TextToSpeech.QUEUE_ADD
        }
        return try {
            engine.speak(text, androidMode, null, utteranceId) == TextToSpeech.SUCCESS
        } catch (_: Exception) {
            false
        }
    }

    override fun stop() {
        val engine = synchronized(lock) { tts } ?: return
        try {
            engine.stop()
        } catch (_: Exception) {
            // Ignore stop failures during teardown.
        }
    }

    override fun shutdown() {
        val engine = synchronized(lock) {
            shutdownRequested = true
            initializing = false
            initGeneration++
            googleFallbackAttempted = false
            readyFlag.set(false)
            val current = tts
            tts = null
            current
        }
        safeShutdownEngine(engine)
    }

    private fun safeShutdownEngine(engine: TextToSpeech?) {
        if (engine == null) return
        try {
            engine.stop()
        } catch (_: Exception) {
            // Ignore stop errors during fallback or teardown.
        }
        try {
            engine.shutdown()
        } catch (_: Exception) {
            // Ignore shutdown errors during fallback or teardown.
        }
    }

    companion object {
        private const val GOOGLE_TTS_ENGINE_PACKAGE = "com.google.android.tts"

        internal fun buildTtsLocaleFallbackChain(requested: Locale): List<Locale> {
            val chain = mutableListOf<Locale>()
            val seenTags = HashSet<String>()

            fun addUnique(candidate: Locale) {
                val tag = candidate.toLanguageTag().lowercase(Locale.ROOT)
                if (tag.isNotEmpty() && seenTags.add(tag)) {
                    chain.add(candidate)
                }
            }

            addUnique(requested)
            if (requested.country.isNotEmpty() && requested.language.isNotEmpty()) {
                addUnique(Locale.forLanguageTag(requested.language))
            }
            if (requested.language.equals("ar", ignoreCase = true)) {
                addUnique(Locale.forLanguageTag("ar-SA"))
                addUnique(Locale.forLanguageTag("ar-EG"))
                addUnique(Locale.forLanguageTag("ar-AE"))
                addUnique(Locale.forLanguageTag("ar-XA"))
            } else if (requested.language.equals("en", ignoreCase = true)) {
                addUnique(Locale.US)
                addUnique(Locale.UK)
            }
            return chain
        }
    }
}
