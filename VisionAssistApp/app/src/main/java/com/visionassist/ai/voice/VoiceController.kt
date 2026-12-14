package com.visionassist.ai.voice

import com.visionassist.ai.core.VoiceLocaleConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface VoiceCommand {
    data object WakeWord : VoiceCommand
    data class Destination(val spokenText: String) : VoiceCommand
    data object Confirm : VoiceCommand
    data object Reject : VoiceCommand
    data object StopNavigation : VoiceCommand
    data object Cancel : VoiceCommand
    data object Retry : VoiceCommand
    data object Repeat : VoiceCommand
}

interface VoiceController {
    val localeConfig: VoiceLocaleConfig
    val isListening: StateFlow<Boolean>

    fun startWakeWordListening()
    fun stopListening()
    fun promptDestination()
    fun stopSession()
}

/**
 * Slice 1 no-op stub for Voice Controller (Vosk wake-word & Android STT implemented in Slice 2).
 */
class NoOpVoiceController(
    override val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US
) : VoiceController {
    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    override fun startWakeWordListening() = Unit
    override fun stopListening() = Unit
    override fun promptDestination() = Unit
    override fun stopSession() = Unit
}
