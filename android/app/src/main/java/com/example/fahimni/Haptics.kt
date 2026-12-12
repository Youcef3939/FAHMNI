package com.example.fahimni

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Vibration patterns: one pulse for guidance, two for stop states, one long for captured. */
enum class Buzz(val timings: LongArray) {
    ONE(longArrayOf(0, 80)),
    TWO(longArrayOf(0, 80, 100, 80)),
    LONG(longArrayOf(0, 500)),
    OFFLINE(longArrayOf(0, 250, 150, 250)),  // the app has fallen back to offline
}

/** Vibration to confirm an action. */
fun vibrate(context: Context, buzz: Buzz = Buzz.ONE) {
    val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    } ?: return
    vibrator.vibrate(VibrationEffect.createWaveform(buzz.timings, -1))
}
