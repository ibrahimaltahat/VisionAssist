package com.visionassist.ai.voice

import com.visionassist.ai.audio.ConcisenessGate
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.PermissionFaultHandler
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class IntentClassifierAndGrammarTest {

    private val config = VoiceLocaleConfig.EN_US
    private val classifier = IntentClassifier(config)

    @Test
    fun extractsVoskJsonAndMatchesWakeWordWhileIgnoringUnknownTokens() {
        assertTrue(classifier.isWakeWord("""{"text" : "hey vision"}"""))
        assertTrue(classifier.isWakeWord("""{"partial" : "hey vision"}"""))
        assertFalse(classifier.isWakeWord("""{"text" : "[unk]"}"""))
        assertFalse(classifier.isWakeWord("""{"text" : ""}"""))
        assertTrue(classifier.isUnknownOrBlank("""{"text" : "[unk] [unk]"}"""))
    }

    @Test
    fun classifiesDestinationConfirmationAndActiveSessionIntentsAccurately() {
        // Destination entry preserves place names containing "stop" without false-cancelling.
        val busStopDest = classifier.classifyDestinationUtterance("Bus Stop Cafe")
        assertEquals(VoiceCommand.Destination("Bus Stop Cafe"), busStopDest)
        assertEquals(VoiceCommand.Cancel, classifier.classifyDestinationUtterance("Cancel"))
        assertEquals(VoiceCommand.StopNavigation, classifier.classifyDestinationUtterance("stop navigation"))

        // Verbal confirmation
        assertEquals(VoiceCommand.Confirm, classifier.classifyConfirmation("Yes"))
        assertEquals(VoiceCommand.Reject, classifier.classifyConfirmation("No"))
        assertEquals(VoiceCommand.Cancel, classifier.classifyConfirmation("Cancel"))
        assertNull(classifier.classifyConfirmation("yes and no"))
        assertNull(classifier.classifyConfirmation("something else"))

        // Active session commands
        assertEquals(VoiceCommand.StopNavigation, classifier.classifyActiveSessionCommand("stop navigation"))
        assertEquals(VoiceCommand.Cancel, classifier.classifyActiveSessionCommand("cancel"))
        assertEquals(VoiceCommand.Retry, classifier.classifyActiveSessionCommand("retry"))
        assertEquals(VoiceCommand.Repeat, classifier.classifyActiveSessionCommand("repeat"))
        assertNull(classifier.classifyActiveSessionCommand("random noise"))
    }

    @Test
    fun voskGrammarJsonMatchesSpecExactlyAndAllLocalePromptsMeetConcisenessCap() {
        assertEquals(
            """["hey vision", "[unk]"]""",
            VoskWakeWordEngine.buildGrammarJson(config.passiveWakeWordGrammar)
        )
        assertEquals(
            """["stop navigation", "cancel", "retry", "repeat", "[unk]"]""",
            VoskWakeWordEngine.buildGrammarJson(config.activeCommandGrammar)
        )

        val allPrompts = listOf(
            config.readyPrompt,
            config.safetyDisclaimer,
            config.destinationPrompt,
            config.confirmationPrompt,
            config.navigationStoppedPrompt,
            config.noActiveSessionPrompt,
            config.arrivedPrompt,
            config.micPermissionRequiredPrompt,
            config.cameraPermissionRequiredPrompt,
            config.visionFaultPrompt,
            config.initFailurePrompt,
            config.voskFaultPrompt,
            config.repeatDestinationPrompt,
            config.destinationNotFoundPrompt,
            config.destinationAbortedPrompt,
            config.repeatConfirmationPrompt,
            config.confirmationAbortedPrompt,
            config.repeatStopCommandPrompt,
            config.stopCommandAbortedPrompt,
            config.cancelledPrompt,
            config.destinationRejectedPrompt,
            config.sessionStartedPrompt,
            config.exitingPrompt
        )
        for (prompt in allPrompts) {
            assertTrue(
                ConcisenessGate.wordCount(prompt) <= ConcisenessGate.MAX_WORDS,
                "Prompt exceeded 12 words: '$prompt'"
            )
        }
    }

    @Test
    fun voskExtractorCompletionCheckVerifiesMarkerAndRequiredModelFiles(@TempDir tempDir: Path) {
        val modelDir = tempDir.toFile()
        assertFalse(VoskModelAssetExtractor.isExtractionComplete(modelDir))

        File(modelDir, ".visionassist_vosk_v1_ready").writeText("ok")
        assertFalse(VoskModelAssetExtractor.isExtractionComplete(modelDir))

        val requiredFiles = listOf(
            "am/final.mdl",
            "conf/model.conf",
            "graph/Gr.fst",
            "graph/HCLr.fst",
            "ivector/final.ie"
        )
        for (rel in requiredFiles) {
            val file = File(modelDir, rel)
            file.parentFile?.mkdirs()
            file.writeBytes(byteArrayOf(1, 2, 3))
        }
        assertTrue(VoskModelAssetExtractor.isExtractionComplete(modelDir))
    }

    @Test
    fun permissionFaultHandlerIsolatesMicTtsAndVoskFaultsIndependently() {
        val handler = PermissionFaultHandler(localeConfig = config)
        assertTrue(handler.visionHealthy.value)
        assertTrue(handler.voiceHealthy.value)
        assertTrue(handler.ttsHealthy.value)

        val micPrompt = handler.onMicPermissionResult(false)
        assertEquals(config.micPermissionRequiredPrompt, micPrompt)
        assertFalse(handler.micPermissionGranted.value)
        assertEquals(FaultSource.PERMISSION, handler.latestFault.value?.source)

        val voskPrompt = handler.reportVoskFault("Vosk load error", recoverable = false)
        assertEquals(config.initFailurePrompt, voskPrompt)
        assertFalse(handler.voiceHealthy.value)
        assertTrue(handler.visionHealthy.value, "Vosk fault must NOT disable Vision health")

        handler.reportTtsFault("TTS synthesis error", recoverable = true)
        assertFalse(handler.ttsHealthy.value)
        assertTrue(handler.visionHealthy.value, "TTS fault must NOT disable Vision health")
        assertEquals(3, handler.faultBuffer.size)
    }
}
