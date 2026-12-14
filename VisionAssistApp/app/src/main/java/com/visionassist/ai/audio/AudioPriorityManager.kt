package com.visionassist.ai.audio

import com.visionassist.ai.core.Clock
import com.visionassist.ai.core.DetectedObstacle
import com.visionassist.ai.core.MonotonicClock
import com.visionassist.ai.core.SpatialZone
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.PermissionFaultHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

enum class AudioPriority {
    HIGH_OBSTACLE,
    NORMAL_NAVIGATION,
    SYSTEM
}

data class ObstacleAlertKey(
    val obstacleClass: String,
    val spatialZone: SpatialZone
)

/**
 * Enforces NFR-02 spoken conciseness cap (<= 12 words) across alerts, navigation cues, and prompts.
 */
object ConcisenessGate {
    const val MAX_WORDS: Int = 12
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun wordCount(text: String): Int =
        text.trim().split(WHITESPACE_REGEX).count { it.isNotEmpty() }

    fun enforce(text: String, maxWords: Int = MAX_WORDS): String {
        val words = text.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""
        return if (words.size <= maxWords) {
            words.joinToString(" ")
        } else {
            words.take(maxWords).joinToString(" ")
        }
    }
}

interface AudioPriorityManager {
    val lastSpokenText: StateFlow<String>
    val isHighPriorityActive: StateFlow<Boolean>
    val isTtsHealthy: StateFlow<Boolean>
    val simulatedTtsFailure: StateFlow<Boolean>

    fun initialize(onReady: (Boolean) -> Unit = {})
    fun setSimulatedTtsFailure(enabled: Boolean)

    /**
     * Processes a full Vision frame's detected obstacles:
     * - Updates 2-frame absence cessation tracking for all active alert keys (UC-08 Alt 1a).
     * - Dispatches the highest-priority obstacle (already ranked by ObstacleAnalyzer) if any.
     * Returns true if an obstacle alert was dispatched (via TTS or haptic fallback).
     */
    fun onVisionFrameProcessed(obstacles: List<DetectedObstacle>): Boolean

    /**
     * Enqueues a high-priority obstacle alert with 3.0-second deduplication and immediate
     * preemption over normal cues (FR-13, UC-06 Alt 5a, UC-08 Step 4).
     */
    fun enqueueObstacleAlert(obstacle: DetectedObstacle): Boolean

    /**
     * Backwards-compatible Slice 1 entry point delegating to enqueueObstacleAlert.
     */
    fun announceObstacle(obstacle: DetectedObstacle) {
        enqueueObstacleAlert(obstacle)
    }

    /**
     * Enqueues a routine normal-priority navigation cue (<= 12 words).
     * Dispatched via QUEUE_ADD only when no high-priority alert is active; otherwise deferred.
     */
    fun enqueueNavigationCue(cue: String): Boolean

    /**
     * Announces a system or voice-interaction prompt (<= 12 words).
     */
    fun announceSystemPrompt(prompt: String, flush: Boolean = false)

    /**
     * Speaks a system prompt and suspends until TTS finishes, fails, or times out.
     * Prevents Android SpeechRecognizer from capturing the app's own TTS audio.
     */
    suspend fun speakSystemPromptAndAwait(
        prompt: String,
        flush: Boolean = false,
        timeoutMs: Long = DEFAULT_PROMPT_AWAIT_TIMEOUT_MS
    ): Boolean

    fun clearAndStop()
    fun shutdown()

    companion object {
        const val DEFAULT_PROMPT_AWAIT_TIMEOUT_MS: Long = 8_000L
    }
}

/**
 * Production Audio Priority Manager implementing FR-03, FR-13, NFR-02, UC-06, UC-08,
 * and TECH_SPEC Items 12 & 13 behind pure Kotlin ports (TtsPort, HapticsPort, Clock).
 */
class DefaultAudioPriorityManager(
    private val ttsPort: TtsPort,
    private val hapticsPort: HapticsPort,
    private val faultHandler: PermissionFaultHandler = PermissionFaultHandler(),
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val clock: Clock = MonotonicClock
) : AudioPriorityManager, TtsUtteranceListener {

    private val lock = Any()
    private val utteranceCounter = AtomicLong(0L)

    private val lastAnnouncedAtMs = mutableMapOf<ObstacleAlertKey, Long>()
    private val consecutiveAbsentFrames = mutableMapOf<ObstacleAlertKey, Int>()
    private val pendingNormalQueue = ArrayDeque<String>(MAX_PENDING_NORMAL_CUES)
    private val utteranceCompletions = mutableMapOf<String, CompletableDeferred<Boolean>>()

    private var activeHighUtteranceId: String? = null

    private val _lastSpokenText = MutableStateFlow("")
    override val lastSpokenText: StateFlow<String> = _lastSpokenText.asStateFlow()

    private val _isHighPriorityActive = MutableStateFlow(false)
    override val isHighPriorityActive: StateFlow<Boolean> = _isHighPriorityActive.asStateFlow()

    private val _isTtsHealthy = MutableStateFlow(true)
    override val isTtsHealthy: StateFlow<Boolean> = _isTtsHealthy.asStateFlow()

    private val _simulatedTtsFailure = MutableStateFlow(false)
    override val simulatedTtsFailure: StateFlow<Boolean> = _simulatedTtsFailure.asStateFlow()

    init {
        ttsPort.setListener(this)
    }

    override fun initialize(onReady: (Boolean) -> Unit) {
        ttsPort.initialize(localeConfig.activeLocale) { ready ->
            if (ready) {
                if (!_simulatedTtsFailure.value) {
                    _isTtsHealthy.value = true
                    faultHandler.resetTtsHealth()
                }
            } else {
                _isTtsHealthy.value = false
                faultHandler.reportTtsFault(
                    message = "Android TTS failed to initialize for ${localeConfig.languageTag}; haptic fallback armed.",
                    recoverable = true
                )
            }
            onReady(ready)
        }
    }

    override fun setSimulatedTtsFailure(enabled: Boolean) {
        _simulatedTtsFailure.value = enabled
        if (enabled) {
            _isTtsHealthy.value = false
            faultHandler.reportTtsFault(
                message = "Simulated TTS failure enabled for haptic fallback verification.",
                recoverable = true
            )
        } else if (ttsPort.isReady) {
            _isTtsHealthy.value = true
            faultHandler.resetTtsHealth()
        }
    }

    override fun onVisionFrameProcessed(obstacles: List<DetectedObstacle>): Boolean {
        val visibleKeys = obstacles.mapTo(HashSet(obstacles.size)) {
            ObstacleAlertKey(it.label, it.spatialZone)
        }

        synchronized(lock) {
            val iterator = lastAnnouncedAtMs.keys.iterator()
            while (iterator.hasNext()) {
                val trackedKey = iterator.next()
                if (trackedKey in visibleKeys) {
                    consecutiveAbsentFrames[trackedKey] = 0
                } else {
                    val misses = (consecutiveAbsentFrames[trackedKey] ?: 0) + 1
                    if (misses >= ABSENCE_RESET_FRAMES) {
                        iterator.remove()
                        consecutiveAbsentFrames.remove(trackedKey)
                    } else {
                        consecutiveAbsentFrames[trackedKey] = misses
                    }
                }
            }
        }

        val topObstacle = obstacles.firstOrNull() ?: return false
        return enqueueObstacleAlert(topObstacle)
    }

    override fun enqueueObstacleAlert(obstacle: DetectedObstacle): Boolean {
        val key = ObstacleAlertKey(obstacle.label, obstacle.spatialZone)
        val nowMs = clock.nowMs()
        val spokenText = ConcisenessGate.enforce(localeConfig.formatObstacleWarning(obstacle))
        if (spokenText.isEmpty()) return false

        val utteranceId: String
        val cancelledDeferreds: List<CompletableDeferred<Boolean>>

        synchronized(lock) {
            consecutiveAbsentFrames[key] = 0
            val previousTime = lastAnnouncedAtMs[key]
            if (previousTime != null && (nowMs - previousTime) < OBSTACLE_COOLDOWN_MS) {
                return false
            }

            lastAnnouncedAtMs[key] = nowMs
            utteranceId = nextUtteranceId("high")

            // High-priority obstacle immediately preempts any in-flight system/normal utterances.
            cancelledDeferreds = utteranceCompletions.values.toList()
            utteranceCompletions.clear()

            if (_simulatedTtsFailure.value || !ttsPort.isReady) {
                activeHighUtteranceId = null
                _isHighPriorityActive.value = false
            } else {
                activeHighUtteranceId = utteranceId
                _isHighPriorityActive.value = true
            }
        }

        cancelledDeferreds.forEach { it.complete(false) }

        if (_simulatedTtsFailure.value || !ttsPort.isReady) {
            triggerHapticFallback(
                spokenText = spokenText,
                reason = if (_simulatedTtsFailure.value) {
                    "Simulated TTS failure during urgent obstacle alert."
                } else {
                    "TTS unavailable/not initialized during urgent obstacle alert."
                }
            )
            return true
        }

        val dispatched = ttsPort.speak(spokenText, TtsQueueMode.FLUSH, utteranceId)
        if (!dispatched) {
            synchronized(lock) {
                if (activeHighUtteranceId == utteranceId) {
                    activeHighUtteranceId = null
                    _isHighPriorityActive.value = false
                }
            }
            triggerHapticFallback(
                spokenText = spokenText,
                reason = "TTS speak(QUEUE_FLUSH) returned failure during urgent obstacle alert."
            )
            return true
        }

        _lastSpokenText.value = spokenText
        return true
    }

    override fun enqueueNavigationCue(cue: String): Boolean {
        val conciseCue = ConcisenessGate.enforce(cue)
        if (conciseCue.isEmpty()) return false

        val utteranceId: String? = synchronized(lock) {
            if (_isHighPriorityActive.value) {
                enqueueDeferredNormalLocked(conciseCue)
                null
            } else {
                nextUtteranceId("nav")
            }
        }

        if (utteranceId == null) {
            // Deferred safely while high-priority obstacle alert is active.
            return false
        }

        return dispatchNormalUtterance(conciseCue, utteranceId)
    }

    override fun announceSystemPrompt(prompt: String, flush: Boolean) {
        val concisePrompt = ConcisenessGate.enforce(prompt)
        if (concisePrompt.isEmpty()) return

        if (_simulatedTtsFailure.value || !ttsPort.isReady) {
            _lastSpokenText.value = concisePrompt
            return
        }

        val utteranceId = synchronized(lock) {
            if (!flush && _isHighPriorityActive.value) {
                enqueueDeferredNormalLocked(concisePrompt)
                return
            }
            nextUtteranceId("sys")
        }

        val mode = if (flush) TtsQueueMode.FLUSH else TtsQueueMode.ADD
        val ok = ttsPort.speak(concisePrompt, mode, utteranceId)
        if (ok) {
            _lastSpokenText.value = concisePrompt
        } else {
            _isTtsHealthy.value = false
            faultHandler.reportTtsFault(
                message = "TTS failed while speaking system prompt.",
                recoverable = true
            )
        }
    }

    override suspend fun speakSystemPromptAndAwait(
        prompt: String,
        flush: Boolean,
        timeoutMs: Long
    ): Boolean {
        val concisePrompt = ConcisenessGate.enforce(prompt)
        if (concisePrompt.isEmpty()) return false

        if (_simulatedTtsFailure.value || !ttsPort.isReady) {
            _lastSpokenText.value = concisePrompt
            return false
        }

        val utteranceId = nextUtteranceId("sys_await")
        val deferred = CompletableDeferred<Boolean>()
        synchronized(lock) {
            utteranceCompletions[utteranceId] = deferred
        }

        val mode = if (flush) TtsQueueMode.FLUSH else TtsQueueMode.ADD
        val started = ttsPort.speak(concisePrompt, mode, utteranceId)
        if (!started) {
            synchronized(lock) {
                utteranceCompletions.remove(utteranceId)
            }
            _isTtsHealthy.value = false
            faultHandler.reportTtsFault(
                message = "TTS speak failed for system prompt '$concisePrompt'.",
                recoverable = true
            )
            return false
        }

        _lastSpokenText.value = concisePrompt
        return try {
            withTimeoutOrNull(timeoutMs) {
                deferred.await()
            } ?: false
        } finally {
            synchronized(lock) {
                utteranceCompletions.remove(utteranceId)
            }
        }
    }

    override fun onStart(utteranceId: String) {
        // State is tracked synchronously at dispatch time to avoid preemption windows.
    }

    override fun onDone(utteranceId: String) {
        val completion: CompletableDeferred<Boolean>?
        val cuesToDrain: List<Pair<String, String>>

        synchronized(lock) {
            completion = utteranceCompletions.remove(utteranceId)
            if (activeHighUtteranceId == utteranceId) {
                activeHighUtteranceId = null
                _isHighPriorityActive.value = false
                cuesToDrain = drainPendingNormalLocked()
            } else {
                cuesToDrain = emptyList()
            }
        }

        completion?.complete(true)
        cuesToDrain.forEach { (cueText, cueUtteranceId) ->
            dispatchNormalUtterance(cueText, cueUtteranceId)
        }
    }

    override fun onError(utteranceId: String, reason: String) {
        val completion: CompletableDeferred<Boolean>?
        val wasHighPriority: Boolean

        synchronized(lock) {
            completion = utteranceCompletions.remove(utteranceId)
            wasHighPriority = (activeHighUtteranceId == utteranceId)
            if (wasHighPriority) {
                activeHighUtteranceId = null
                _isHighPriorityActive.value = false
            }
        }

        completion?.complete(false)

        if (wasHighPriority) {
            triggerHapticFallback(
                spokenText = _lastSpokenText.value.ifEmpty { "Urgent obstacle ahead" },
                reason = "TTS utterance error during urgent obstacle alert: $reason"
            )
        } else {
            _isTtsHealthy.value = false
            faultHandler.reportTtsFault(
                message = "TTS utterance error: $reason",
                recoverable = true
            )
        }
    }

    override fun clearAndStop() {
        val pendingCompletions: List<CompletableDeferred<Boolean>>
        synchronized(lock) {
            activeHighUtteranceId = null
            _isHighPriorityActive.value = false
            pendingNormalQueue.clear()
            lastAnnouncedAtMs.clear()
            consecutiveAbsentFrames.clear()
            pendingCompletions = utteranceCompletions.values.toList()
            utteranceCompletions.clear()
        }
        pendingCompletions.forEach { it.complete(false) }
        ttsPort.stop()
    }

    override fun shutdown() {
        clearAndStop()
        ttsPort.setListener(null)
        ttsPort.shutdown()
    }

    private fun dispatchNormalUtterance(conciseCue: String, utteranceId: String): Boolean {
        if (_simulatedTtsFailure.value || !ttsPort.isReady) {
            _isTtsHealthy.value = false
            return false
        }
        val dispatched = ttsPort.speak(conciseCue, TtsQueueMode.ADD, utteranceId)
        if (dispatched) {
            _lastSpokenText.value = conciseCue
        } else {
            _isTtsHealthy.value = false
            faultHandler.reportTtsFault(
                message = "TTS speak(QUEUE_ADD) failed for navigation cue.",
                recoverable = true
            )
        }
        return dispatched
    }

    private fun triggerHapticFallback(spokenText: String, reason: String) {
        _isTtsHealthy.value = false
        faultHandler.reportTtsFault(message = reason, recoverable = true)
        hapticsPort.triggerUrgentObstacleFallback()
        _lastSpokenText.value = "[HAPTIC] $spokenText"
    }

    private fun enqueueDeferredNormalLocked(conciseCue: String) {
        if (pendingNormalQueue.size >= MAX_PENDING_NORMAL_CUES) {
            pendingNormalQueue.removeFirst()
        }
        pendingNormalQueue.addLast(conciseCue)
    }

    private fun drainPendingNormalLocked(): List<Pair<String, String>> {
        if (pendingNormalQueue.isEmpty()) return emptyList()
        val drained = ArrayList<Pair<String, String>>(pendingNormalQueue.size)
        while (pendingNormalQueue.isNotEmpty()) {
            val cue = pendingNormalQueue.removeFirst()
            drained.add(cue to nextUtteranceId("nav"))
        }
        return drained
    }

    private fun nextUtteranceId(prefix: String): String {
        return "${prefix}_${utteranceCounter.incrementAndGet()}"
    }

    companion object {
        const val OBSTACLE_COOLDOWN_MS: Long = 3_000L
        const val ABSENCE_RESET_FRAMES: Int = 2
        const val MAX_PENDING_NORMAL_CUES: Int = 3
    }
}

/**
 * No-op AudioPriorityManager retained for Slice 1 compatibility or isolated previews.
 */
class NoOpAudioPriorityManager : AudioPriorityManager {
    private val _lastSpokenText = MutableStateFlow("")
    override val lastSpokenText: StateFlow<String> = _lastSpokenText.asStateFlow()

    private val _isHighPriorityActive = MutableStateFlow(false)
    override val isHighPriorityActive: StateFlow<Boolean> = _isHighPriorityActive.asStateFlow()

    private val _isTtsHealthy = MutableStateFlow(true)
    override val isTtsHealthy: StateFlow<Boolean> = _isTtsHealthy.asStateFlow()

    private val _simulatedTtsFailure = MutableStateFlow(false)
    override val simulatedTtsFailure: StateFlow<Boolean> = _simulatedTtsFailure.asStateFlow()

    override fun initialize(onReady: (Boolean) -> Unit) = onReady(true)
    override fun setSimulatedTtsFailure(enabled: Boolean) {
        _simulatedTtsFailure.value = enabled
    }
    override fun onVisionFrameProcessed(obstacles: List<DetectedObstacle>): Boolean = false
    override fun enqueueObstacleAlert(obstacle: DetectedObstacle): Boolean = false
    override fun enqueueNavigationCue(cue: String): Boolean = false
    override fun announceSystemPrompt(prompt: String, flush: Boolean) = Unit
    override suspend fun speakSystemPromptAndAwait(prompt: String, flush: Boolean, timeoutMs: Long): Boolean = true
    override fun clearAndStop() = Unit
    override fun shutdown() = Unit
}
