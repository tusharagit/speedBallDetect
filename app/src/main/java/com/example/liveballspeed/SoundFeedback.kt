package com.example.liveballspeed

import android.media.AudioManager
import android.media.ToneGenerator

class SoundFeedback {
    private val toneGenerator: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, 85)
    } catch (_: Exception) {
        null
    }

    fun playSpeedCapturedBeep() {
        toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 160)
    }

    fun release() {
        toneGenerator?.release()
    }
}
