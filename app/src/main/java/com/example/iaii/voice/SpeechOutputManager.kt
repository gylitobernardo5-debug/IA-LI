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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Gestor de resposta falada da IA Ii:
 * - Quando um motor TTS externo (ElevenLabs / OpenAI / Personalizado) está ativo:
 *   sintetiza áudio MP3 natural real via HTTPS e REPRODUZ com MediaPlayer.prepareAsync()
 *   sem NUNCA cair silenciosamente na voz robótica padrão do Android!
 *   Qualquer erro (chave inválida, quota, voz em falta, rede) é comunicado via onSpeechError.
 * - O motor nativo Android só é usado quando explicitamente selecionado/desativado o externo,
 *   sendo inicializado de forma preguiçosa (lazy) para arranque rápido no Itel A50.
 */
class SpeechOutputManager(
    context: Context,
    private val preferencesRepository: PreferencesRepository? = null,
    private val secureKeyRepository: SecureKeyRepository? = null
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var tts: TextToSpeech? = null
    private var ttsInitializing: Boolean = false
    private var ready: Boolean = false
    private var pendingNativeUtterance: String? = null
    private var mediaPlayer: MediaPlayer? = null
    private var currentAudioFile: File? = null
    private var speakJob: Job? = null

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    @Volatile
    var onSpeakingChanged: ((Boolean, String) -> Unit)? = null

    @Volatile
    var onSpeechError: ((String) -> Unit)? = null

    private fun notifySpeaking(active: Boolean, text: String) {
        _isSpeaking.value = active
        onSpeakingChanged?.invoke(active, text)
    }

    private fun ensureNativeTtsInitialized(onReady: (() -> Unit)? = null) {
        if (ready && tts != null) {
            onReady?.invoke()
            return
        }
        if (ttsInitializing) {
            return
        }
        ttsInitializing = true
        tts = TextToSpeech(appContext) { status ->
            ttsInitializing = false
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
                        notifySpeaking(true, pendingNativeUtterance.orEmpty())
                    }

                    override fun onDone(utteranceId: String?) {
                        notifySpeaking(false, "")
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        notifySpeaking(false, "")
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        notifySpeaking(false, "")
                    }
                })
                if (ready) {
                    val queued = pendingNativeUtterance
                    if (!queued.isNullOrBlank()) {
                        pendingNativeUtterance = null
                        speakNativeInternal(queued)
                    } else {
                        onReady?.invoke()
                    }
                } else {
                    notifySpeaking(false, "")
                }
            } else {
                notifySpeaking(false, "")
            }
        }
    }

    fun speak(message: String) {
        val clean = message.trim().take(360)
        if (clean.isBlank()) return

        val settings = preferencesRepository?.settings?.value
        val preset = settings?.let { VoiceProviderPreset.fromId(it.voiceEngineProvider) }
        val externalConfigured = settings != null &&
            settings.voiceEngineEnabled &&
            preset != null &&
            preset.supportsExternalTts

        if (externalConfigured) {
            speakJob?.cancel()
            stopAudioOnly()
            speakJob = scope.launch {
                val apiKey = withContext(Dispatchers.IO) {
                    secureKeyRepository?.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT).orEmpty()
                }
                if (apiKey.isBlank()) {
                    val err = "Voz externa (${preset.displayName}) sem API Key configurada. Adicione a chave nas Definições."
                    if (settings.allowAndroidTtsFallback) {
                        onSpeechError?.invoke("$err A usar síntese Android alternativa conforme configurado.")
                        speakNativeInternal(clean)
                    } else {
                        onSpeechError?.invoke(err)
                        notifySpeaking(false, "")
                    }
                    return@launch
                }
                notifySpeaking(true, clean)
                val fallbackModels = settings.voiceWorkingModelsCsv
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val candidateModels = buildList {
                    val primary = settings.voiceEngineModel.trim().ifBlank { preset.defaultModel }
                    if (primary.isNotEmpty()) add(primary)
                    fallbackModels.forEach { if (it !in this) add(it) }
                }.take(3)

                var succeeded = false
                var lastErrorMsg = "Erro desconhecido na síntese de voz."
                for (modelCandidate in candidateModels) {
                    val outFile = File(appContext.cacheDir, "iaii_tts_${System.currentTimeMillis()}.${preset.audioExtension}")
                    when (
                        val res = VoiceApiTester.synthesizeSpeech(
                            preset = preset,
                            baseUrl = settings.voiceEngineBaseUrl,
                            apiKey = apiKey,
                            model = modelCandidate,
                            voiceId = settings.voiceEngineVoiceId,
                            text = clean,
                            outputFile = outFile
                        )
                    ) {
                        is VoiceSynthesisResult.AudioFile -> {
                            succeeded = true
                            playMp3Async(res.file, clean)
                            break
                        }
                        is VoiceSynthesisResult.Error -> {
                            withContext(Dispatchers.IO) { outFile.delete() }
                            lastErrorMsg = res.message
                        }
                    }
                }
                if (!succeeded) {
                    val baseErr = "Erro na voz natural (${preset.displayName}): $lastErrorMsg"
                    if (settings.allowAndroidTtsFallback) {
                        onSpeechError?.invoke("$baseErr A usar síntese Android alternativa conforme configurado.")
                        speakNativeInternal(clean)
                    } else {
                        // Sem fallback silencioso para voz robótica Android: reporta erro real!
                        onSpeechError?.invoke(baseErr)
                        notifySpeaking(false, "")
                    }
                }
            }
        } else {
            if (settings != null && settings.voiceEngineEnabled && preset == VoiceProviderPreset.GROQ) {
                onSpeechError?.invoke("Groq não suporta síntese de voz (TTS) neste endpoint. Selecione Gemini, ElevenLabs, OpenAI ou Android Nativo.")
                notifySpeaking(false, "")
                return
            }
            speakNativeInternal(clean)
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
        sampleText: String = "Olá! Eu sou a voz natural configurada na IA GG."
    ): String {
        stop()
        if (!preset.supportsExternalTts) {
            return if (preset == VoiceProviderPreset.ANDROID_NATIVE) {
                speakNativeInternal(sampleText)
                "A reproduzir amostra com voz nativa Android."
            } else {
                "Este fornecedor (${preset.displayName}) não suporta síntese de voz (TTS) direta."
            }
        }
        if (apiKey.isBlank()) {
            return "Introduza a API Key de ${preset.displayName} antes de testar a voz."
        }
        notifySpeaking(true, sampleText)
        val outFile = File(appContext.cacheDir, "iaii_preview_${System.currentTimeMillis()}.${preset.audioExtension}")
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
                playMp3Async(res.file, sampleText)
                "A reproduzir voz natural (${preset.displayName})."
            }
            is VoiceSynthesisResult.Error -> {
                withContext(Dispatchers.IO) { outFile.delete() }
                notifySpeaking(false, "")
                res.message
            }
        }
    }

    private fun playMp3Async(file: File, utteranceText: String) {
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
                setOnPreparedListener { mp ->
                    try {
                        notifySpeaking(true, utteranceText)
                        mp.start()
                    } catch (_: Exception) {
                        releasePlayer()
                        notifySpeaking(false, "")
                    }
                }
                setOnCompletionListener {
                    releasePlayer()
                    notifySpeaking(false, "")
                }
                setOnErrorListener { _, _, _ ->
                    releasePlayer()
                    onSpeechError?.invoke("Não foi possível reproduzir o áudio da voz natural.")
                    notifySpeaking(false, "")
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
        } catch (e: Exception) {
            releasePlayer()
            onSpeechError?.invoke("Erro no leitor de voz: ${e.localizedMessage ?: "formato inválido"}")
            notifySpeaking(false, "")
        }
    }

    private fun speakNativeInternal(message: String) {
        if (message.isBlank()) {
            notifySpeaking(false, "")
            return
        }
        if (!ready || tts == null) {
            pendingNativeUtterance = message
            ensureNativeTtsInitialized()
            return
        }
        pendingNativeUtterance = message
        notifySpeaking(true, message)
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "iaii_tts_${System.currentTimeMillis()}")
    }

    fun stop() {
        speakJob?.cancel()
        speakJob = null
        stopAudioOnly()
        notifySpeaking(false, "")
    }

    private fun stopAudioOnly() {
        pendingNativeUtterance = null
        releasePlayer()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    private fun releasePlayer() {
        val player = mediaPlayer
        mediaPlayer = null
        val fileToDelete = currentAudioFile
        currentAudioFile = null
        if (player != null) {
            try {
                player.stop()
            } catch (_: Exception) {
            }
            try {
                player.release()
            } catch (_: Exception) {
            }
        }
        if (fileToDelete != null) {
            scope.launch(Dispatchers.IO) {
                fileToDelete.delete()
            }
        }
    }

    fun shutdown() {
        speakJob?.cancel()
        releasePlayer()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
    }
}
