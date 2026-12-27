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

    override val isReady: Boolean
        get() = readyFlag.get()

    override fun setListener(listener: TtsUtteranceListener?) {
        this.listener = listener
    }

    override fun initialize(locale: Locale, onReady: (Boolean) -> Unit) {
        synchronized(lock) {
            if (tts != null) {
                onReady(readyFlag.get())
                return
            }
            try {
                tts = TextToSpeech(context.applicationContext) { status ->
                    handleInitStatus(status, locale, onReady)
                }
            } catch (_: Exception) {
                readyFlag.set(false)
                tts = null
                onReady(false)
            }
        }
    }

    private fun handleInitStatus(status: Int, locale: Locale, onReady: (Boolean) -> Unit) {
        if (status != TextToSpeech.SUCCESS) {
            readyFlag.set(false)
            onReady(false)
            return
        }

        val engine = synchronized(lock) { tts } ?: run {
            readyFlag.set(false)
            onReady(false)
            return
        }

        try {
            var resolvedLocale = locale
            var langStatus = engine.setLanguage(resolvedLocale)
            if ((langStatus == TextToSpeech.LANG_MISSING_DATA ||
                    langStatus == TextToSpeech.LANG_NOT_SUPPORTED) &&
                locale.country.isNotEmpty()
            ) {
                val fallbackLocale = Locale.forLanguageTag(locale.language)
                langStatus = engine.setLanguage(fallbackLocale)
                if (langStatus != TextToSpeech.LANG_MISSING_DATA &&
                    langStatus != TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    resolvedLocale = fallbackLocale
                }
            }
            if (langStatus == TextToSpeech.LANG_MISSING_DATA ||
                langStatus == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                readyFlag.set(false)
                onReady(false)
                return
            }

            selectOfflineVoiceIfAvailable(engine, resolvedLocale)
            engine.setOnUtteranceProgressListener(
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
            readyFlag.set(true)
            onReady(true)
        } catch (_: Exception) {
            readyFlag.set(false)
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
            readyFlag.set(false)
            val current = tts
            tts = null
            current
        }
        try {
            engine?.stop()
            engine?.shutdown()
        } catch (_: Exception) {
            // Ignore shutdown errors.
        }
    }
}
