package com.theveloper.pixelplay.data.ai.dj

import android.content.Context
import android.speech.tts.TextToSpeech
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lightweight Spanish TTS voice host (DJ Livi style) that announces set intros and hype
 * transitions using Android's native speech synthesizer without external audio files.
 */
@Singleton
class PersonalDjVoiceHost @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private var tts: TextToSpeech? = null
    @Volatile
    private var ready = false
    @Volatile
    private var pendingText: String? = null

    fun speak(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        if (tts == null) {
            pendingText = clean
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts ?: return@TextToSpeech
                    val mx = Locale("es", "MX")
                    val res = engine.setLanguage(mx)
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        engine.setLanguage(Locale("es", "ES"))
                    }
                    engine.setSpeechRate(1.06f)
                    engine.setPitch(0.98f)
                    ready = true
                    pendingText?.let { queued ->
                        pendingText = null
                        engine.speak(queued, TextToSpeech.QUEUE_FLUSH, null, "dj_comment_${System.currentTimeMillis()}")
                    }
                } else {
                    Timber.tag("PersonalDjVoiceHost").w("TTS init failed status=%d", status)
                }
            }
            return
        }
        if (ready) {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "dj_comment_${System.currentTimeMillis()}")
        } else {
            pendingText = clean
        }
    }

    fun stop() {
        pendingText = null
        runCatching { tts?.stop() }
    }
}
