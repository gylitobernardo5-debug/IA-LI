package com.example.iaii.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Síntese de voz opcional em Português (prioridade: pt-MZ -> pt-PT -> pt-BR -> pt).
 */
class SpeechOutputManager(context: Context) {
    private var tts: TextToSpeech? = null
    private var ready: Boolean = false

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                val candidates = listOf(
                    Locale.Builder().setLanguage("pt").setRegion("MZ").build(),
                    Locale.Builder().setLanguage("pt").setRegion("PT").build(),
                    Locale.Builder().setLanguage("pt").setRegion("BR").build(),
                    Locale.Builder().setLanguage("pt").build()
                )
                for (locale in candidates) {
                    val res = engine.isLanguageAvailable(locale)
                    if (res >= TextToSpeech.LANG_AVAILABLE) {
                        engine.language = locale
                        ready = true
                        break
                    }
                }
            }
        }
    }

    fun speak(message: String) {
        if (!ready || message.isBlank()) return
        tts?.speak(message.take(280), TextToSpeech.QUEUE_FLUSH, null, "iaii_tts")
    }

    fun stop() {
        tts?.stop()
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }
}
