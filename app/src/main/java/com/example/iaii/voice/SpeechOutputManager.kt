package com.example.iaii.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.example.iaii.storage.PreferencesRepository
import com.example.iaii.storage.SecureKeyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Gestor de resposta falada da IA Ii:
 * - Quando um motor TTS externo (ElevenLabs / OpenAI / Personalizado) está ativo e
 *   configurado com API Key encriptada, sintetiza áudio MP3 natural real via HTTPS.
 * - Caso contrário (ou se falhar a rede), usa automaticamente TextToSpeech nativo Android.
 * - Notifica início/fim da fala via onSpeakingChanged para pausar e retomar a voz contínua.
 */
class SpeechOutputManager(
    context: Context,
    private val preferencesRepository: PreferencesRepository? = null,
    private val secureKeyRepository: SecureKeyRepository? = null
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var tts: TextToSpeech? = null
    private var ready: Boolean = false
    private var mediaPlayer: MediaPlayer? = null
    private var currentAudioFile: File? = null

    @Volatile
    var onSpeakingChanged: ((Boolean) -> Unit)? = null

    init {
        tts = TextToSpeech(appContext) { status ->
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
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        onSpeakingChanged?.invoke(true)
                    }

                    override fun onDone(utteranceId: String?) {
                        onSpeakingChanged?.invoke(false)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        onSpeakingChanged?.invoke(false)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        onSpeakingChanged?.invoke(false)
                    }
                })
            }
        }
    }

    fun speak(message: String) {
        val clean = message.trim().take(360)
        if (clean.isBlank()) return

        val settings = preferencesRepository?.settings?.value
        val preset = settings?.let { VoiceProviderPreset.fromId(it.voiceEngineProvider) }
        val apiKey = secureKeyRepository?.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT).orEmpty()

        val shouldUseExternal = settings != null &&
            settings.voiceEngineEnabled &&
            preset != null &&
            preset.supportsExternalTts &&
            apiKey.isNotBlank()

        if (shouldUseExternal) {
            scope.launch {
                stop()
                onSpeakingChanged?.invoke(true)
                val outFile = File(appContext.cacheDir, "iaii_tts_${System.currentTimeMillis()}.mp3")
                when (
                    val res = VoiceApiTester.synthesizeSpeech(
                        preset = preset,
                        baseUrl = settings.voiceEngineBaseUrl,
                        apiKey = apiKey,
                        model = settings.voiceEngineModel,
                        voiceId = settings.voiceEngineVoiceId,
                        text = clean,
                        outputFile = outFile
                    )
                ) {
                    is VoiceSynthesisResult.AudioFile -> playMp3(res.file)
                    is VoiceSynthesisResult.Error -> {
                        outFile.delete()
                        speakNativeFallback(clean)
                    }
                }
            }
        } else {
            speakNativeFallback(clean)
        }
    }

    /**
     * Testa diretamente uma voz externa sem exigir gravação prévia.
     */
    suspend fun previewExternalVoice(
        preset: VoiceProviderPreset,
        baseUrl: String,
        apiKey: String,
        model: String,
        voiceId: String,
        sampleText: String = "Olá! Eu sou a voz natural configurada na IA Ii."
    ): String {
        stop()
        if (!preset.supportsExternalTts) {
            speakNativeFallback(sampleText)
            return "A reproduzir amostra com voz nativa Android."
        }
        val outFile = File(appContext.cacheDir, "iaii_preview_${System.currentTimeMillis()}.mp3")
        return when (
            val res = VoiceApiTester.synthesizeSpeech(
                preset = preset,
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                voiceId = voiceId,
                text = sampleText,
                outputFile = outFile
            )
        ) {
            is VoiceSynthesisResult.AudioFile -> {
                playMp3(res.file)
                "A reproduzir voz natural (${preset.displayName})."
            }
            is VoiceSynthesisResult.Error -> {
                outFile.delete()
                res.message
            }
        }
    }

    private fun playMp3(file: File) {
        try {
            currentAudioFile = file
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    releasePlayer()
                    onSpeakingChanged?.invoke(false)
                }
                setOnErrorListener { _, _, _ ->
                    releasePlayer()
                    onSpeakingChanged?.invoke(false)
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = player
        } catch (_: Exception) {
            releasePlayer()
            onSpeakingChanged?.invoke(false)
        }
    }

    private fun speakNativeFallback(message: String) {
        if (!ready || message.isBlank()) {
            onSpeakingChanged?.invoke(false)
            return
        }
        onSpeakingChanged?.invoke(true)
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "iaii_tts_${System.currentTimeMillis()}")
    }

    fun stop() {
        releasePlayer()
        tts?.stop()
    }

    private fun releasePlayer() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        currentAudioFile?.delete()
        currentAudioFile = null
    }

    fun shutdown() {
        releasePlayer()
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }
}
