package com.visionassist.ai.audio

import java.util.Locale

enum class TtsQueueMode {
    FLUSH,
    ADD
}

interface TtsUtteranceListener {
    fun onStart(utteranceId: String)
    fun onDone(utteranceId: String)
    fun onError(utteranceId: String, reason: String)
}

/**
 * Pure Kotlin port abstracting Android TextToSpeech for deterministic unit testing.
 */
interface TtsPort {
    val isReady: Boolean
    fun setListener(listener: TtsUtteranceListener?)
    fun initialize(locale: Locale, onReady: (Boolean) -> Unit = {})
    fun speak(text: String, queueMode: TtsQueueMode, utteranceId: String): Boolean
    fun stop()
    fun shutdown()
}

/**
 * Pure Kotlin port abstracting Android haptic vibration fallback (UC-08 Exc 5a).
 */
interface HapticsPort {
    fun triggerUrgentObstacleFallback(): Boolean
}
