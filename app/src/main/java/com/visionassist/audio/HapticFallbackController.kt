package com.visionassist.audio

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Abstraction for urgent haptic alert fallback triggered when TTS fails (UC-08 Exc 5a).
 */
interface HapticAlertController {
    /**
     * Triggers the distinct triple urgent vibration waveform.
     * @return true if a vibrator was available and vibration was dispatched.
     */
    fun triggerUrgentAlert(): Boolean

    /** Cancels any ongoing vibration pattern. */
    fun cancel()
}

/**
 * API 29+ compatible haptic vibration fallback controller (TECH_SPEC Item 13).
 *
 * Uses [VibratorManager] on Android 12+ (API 31+) and falls back to [Vibrator] on API 29–30.
 * Dispatches the exact triple urgent pulse waveform:
 * timings = [0, 200, 100, 200, 100, 300] ms, amplitudes = [0, 255, 0, 255, 0, 255], repeat = -1.
 */
open class HapticFallbackController(
    private val context: Context
) : HapticAlertController {

    private fun resolveVibrator(): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(VibratorManager::class.java)
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
    }

    override fun triggerUrgentAlert(): Boolean {
        val vibrator = resolveVibrator() ?: return false
        if (!vibrator.hasVibrator()) return false

        return try {
            val effect = if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(URGENT_TIMINGS, URGENT_AMPLITUDES, REPEAT_NONE)
            } else {
                VibrationEffect.createWaveform(URGENT_TIMINGS, REPEAT_NONE)
            }
            vibrator.vibrate(effect)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    override fun cancel() {
        try {
            resolveVibrator()?.cancel()
        } catch (_: Throwable) {
            // Safe ignore
        }
    }

    companion object {
        /** Distinct triple urgent pulse timings in milliseconds (TECH_SPEC Item 13). */
        val URGENT_TIMINGS: LongArray = longArrayOf(0L, 200L, 100L, 200L, 100L, 300L)

        /** Maximum intensity amplitudes matching [URGENT_TIMINGS] (TECH_SPEC Item 13). */
        val URGENT_AMPLITUDES: IntArray = intArrayOf(0, 255, 0, 255, 0, 255)

        /** Non-repeating one-shot waveform index. */
        const val REPEAT_NONE: Int = -1
    }
}
