package com.visionassist.ai.audio

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Android haptic vibration fallback controller (TECH_SPEC Item 13, UC-08 Exc 5a).
 * Triggered strictly on TTS initialization or speech utterance failure during urgent obstacle alerting.
 */
class HapticFallbackController(
    private val context: Context
) : HapticsPort {

    override fun triggerUrgentObstacleFallback(): Boolean {
        return try {
            val vibrator = resolveVibrator(context) ?: return false
            if (!vibrator.hasVibrator()) {
                return false
            }
            val effect = if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(
                    URGENT_TIMINGS_MS,
                    URGENT_AMPLITUDES,
                    NO_REPEAT
                )
            } else {
                VibrationEffect.createWaveform(URGENT_TIMINGS_MS, NO_REPEAT)
            }
            vibrator.vibrate(effect)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    companion object {
        val URGENT_TIMINGS_MS: LongArray = longArrayOf(0L, 200L, 100L, 200L, 100L, 300L)
        val URGENT_AMPLITUDES: IntArray = intArrayOf(0, 255, 0, 255, 0, 255)
        const val NO_REPEAT: Int = -1
    }
}
