package com.visionassist.ai.voice

import com.visionassist.ai.core.DestinationCandidate
import java.util.Locale

enum class VoskGrammarMode {
    PASSIVE_WAKE_WORD,
    ACTIVE_SESSION_COMMANDS,
    OUTAGE_RECOVERY,
    FAULT_RECOVERY
}

interface WakeWordListener {
    fun onPhraseRecognized(text: String)
    fun onEngineError(reason: String)
}

/**
 * Pure Kotlin port abstracting Vosk offline wake-word / command listening.
 */
interface WakeWordPort {
    val isInitialized: Boolean
    val isListening: Boolean
    val currentMode: VoskGrammarMode?

    suspend fun initialize(): Boolean
    fun startListening(mode: VoskGrammarMode, listener: WakeWordListener): Boolean

    /**
     * Strictly stops and releases Vosk AudioRecord capture BEFORE Android SpeechRecognizer opens.
     */
    fun stopListening()
    fun shutdown()
}

sealed interface SttResult {
    data class Success(
        val transcript: String,
        val alternatives: List<String> = emptyList()
    ) : SttResult
    data object NoMatchOrTimeout : SttResult
    data class Error(val errorCode: Int, val message: String) : SttResult
}

/**
 * Pure Kotlin port abstracting Android SpeechRecognizer for open-ended destination dictation
 * and verbal confirmation (UC-02, UC-03).
 */
interface SttPort {
    fun isAvailable(): Boolean
    suspend fun listenOnce(
        locale: Locale,
        timeoutMs: Long = DEFAULT_STT_TIMEOUT_MS
    ): SttResult

    fun cancel()
    fun shutdown()

    companion object {
        const val DEFAULT_STT_TIMEOUT_MS: Long = 10_000L
    }
}

/**
 * Decoupled lifecycle hooks invoked by VoiceController to start/stop concurrent Vision & Navigation.
 */
interface SessionLifecycleCallbacks {
    fun onStartActiveSession(destination: DestinationCandidate)
    fun onStopActiveSession()
    fun onRetryNavigationRequested(): Boolean = false
    fun onStopNavigationDuringOutage(): Boolean = false
    fun onRepeatCueRequested(): Boolean = false
    fun onExitRequested() = Unit
}
