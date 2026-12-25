package com.example.iaii.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

data class NativeVoiceOption(
    val name: String,
    val label: String,
    val localeTag: String,
    val isMaleHint: Boolean,
    val isOffline: Boolean
)

/**
 * Gestor de resposta falada da IA GG:
 * - Suporta três modos transparentes:
 *   1) Voz neural offline (`vits-piper-pt_PT-tugao-medium` via sherpa-onnx quando o runtime nativo está disponível).
 *   2) Voz natural por API externa (Gemini / ElevenLabs / OpenAI / Personalizado).
 *   3) Voz masculina calibrada nativa do Android (fallback honesto e explícito).
 * - Nunca falha silenciosamente e nunca finge estar a usar um motor neuronal quando usa Android TTS.
 */
class SpeechOutputManager(
    context: Context,
    private val preferencesRepository: PreferencesRepository? = null,
    private val secureKeyRepository: SecureKeyRepository? = null,
    private val piperEngine: PiperSherpaEngine? = null,
    private val voiceModelManager: VoiceModelManager? = null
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

    private val _activeEngineLabel = MutableStateFlow("Android TTS Masculino (calibrado)")
    val activeEngineLabel: StateFlow<String> = _activeEngineLabel.asStateFlow()

    private val _availableNativeVoices = MutableStateFlow<List<NativeVoiceOption>>(emptyList())
    val availableNativeVoices: StateFlow<List<NativeVoiceOption>> = _availableNativeVoices.asStateFlow()

    private val _fallbackNotice = MutableStateFlow<String?>(null)
    val fallbackNotice: StateFlow<String?> = _fallbackNotice.asStateFlow()

    @Volatile
    var onSpeakingChanged: ((Boolean, String) -> Unit)? = null

    @Volatile
    var onSpeechError: ((String) -> Unit)? = null

    private fun notifySpeaking(active: Boolean, text: String) {
        _isSpeaking.value = active
        onSpeakingChanged?.invoke(active, text)
    }

    fun loadNativeVoicesAsync() {
        ensureNativeTtsInitialized {
            refreshAvailableVoices()
        }
    }

    private fun refreshAvailableVoices() {
        val engine = tts ?: return
        val allVoices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        val ptVoices = allVoices.filter { v ->
            val lang = v.locale?.language?.lowercase().orEmpty()
            lang == "pt"
        }
        val selectedList = if (ptVoices.isNotEmpty()) ptVoices else allVoices.take(8)
        val mapped = selectedList.map { v ->
            val lower = v.name.lowercase()
            val maleHint = isMaleVoiceName(lower)
            val localeTag = v.locale?.toLanguageTag().orEmpty()
            val offline = !v.isNetworkConnectionRequired
            val tag = buildString {
                append(if (maleHint) "Masculino" else "Voz")
                append(" • ").append(localeTag.ifBlank { "pt" })
                if (offline) append(" • Offline")
            }
            NativeVoiceOption(
                name = v.name,
                label = "${v.name.substringAfterLast('-').ifBlank { v.name }} ($tag)",
                localeTag = localeTag,
                isMaleHint = maleHint,
                isOffline = offline
            )
        }.sortedWith(
            compareByDescending<NativeVoiceOption> { it.isMaleHint }
                .thenByDescending { it.localeTag.startsWith("pt-PT", ignoreCase = true) || it.localeTag.startsWith("pt-MZ", ignoreCase = true) }
                .thenByDescending { it.isOffline }
                .thenBy { it.name }
        )
        _availableNativeVoices.value = mapped
        applySelectedNativeVoiceAndTuning(engine)
    }

    private fun applySelectedNativeVoiceAndTuning(engine: TextToSpeech) {
        val settings = preferencesRepository?.settings?.value
        val rate = (settings?.voiceSpeechRate ?: DEFAULT_SPEECH_RATE).coerceIn(0.6f, 1.6f)
        val pitch = (settings?.voicePitch ?: DEFAULT_PITCH).coerceIn(0.6f, 1.4f)
        runCatching {
            engine.setSpeechRate(rate)
            engine.setPitch(pitch)
        }

        val desiredName = settings?.voiceSelectedNativeName?.trim().orEmpty()
        val voices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        val chosen: Voice? = if (desiredName.isNotBlank()) {
            voices.firstOrNull { it.name == desiredName }
        } else {
            pickBestMalePortugueseVoice(voices)
        }
        if (chosen != null) {
            runCatching { engine.voice = chosen }
        }
    }

    private fun ensureNativeTtsInitialized(onReady: (() -> Unit)? = null) {
        if (ready && tts != null) {
            tts?.let { applySelectedNativeVoiceAndTuning(it) }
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
                    Locale.Builder().setLanguage("pt").setRegion("PT").build(),
                    Locale.Builder().setLanguage("pt").setRegion("MZ").build(),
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
                refreshAvailableVoices()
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
        val clean = message.trim().take(900)
        if (clean.isBlank()) return

        val settings = preferencesRepository?.settings?.value
        val preferredMode = settings?.voicePreferredMode ?: "neural_offline"
        val preset = settings?.let { VoiceProviderPreset.fromId(it.voiceEngineProvider) }
        val externalConfigured = settings != null &&
            settings.voiceEngineEnabled &&
            preset != null &&
            preset.supportsExternalTts &&
            preferredMode == "external_api"

        // 1) Modo API externa explícito
        if (externalConfigured) {
            speakViaExternalApi(clean, settings, preset)
            return
        }

        // 2) Se o utilizador escolheu API externa nas definições antigas (voiceEngineEnabled=true)
        val legacyExternal = settings != null &&
            settings.voiceEngineEnabled &&
            preset != null &&
            preset.supportsExternalTts &&
            preferredMode != "android_native" &&
            preferredMode != "neural_offline"
        if (legacyExternal) {
            speakViaExternalApi(clean, settings, preset)
            return
        }

        // 3) Modo neural offline (Tugão / sherpa-onnx v1.13.8) — extrai se necessário e gera áudio NOVO fora da UI thread
        if (preferredMode == "neural_offline") {
            val engine = piperEngine
            val manager = voiceModelManager
            if (engine != null && manager != null) {
                speakViaNeuralOffline(clean, engine, manager, settings?.voiceSpeechRate ?: DEFAULT_SPEECH_RATE)
                return
            }
        }

        // 4) Voz nativa Android masculina calibrada
        if (settings != null && settings.voiceEngineEnabled && preset == VoiceProviderPreset.GROQ && preferredMode == "external_api") {
            onSpeechError?.invoke("Groq não suporta síntese de voz (TTS) neste endpoint. Selecione Gemini, ElevenLabs, OpenAI, Neural Offline ou Android Nativo.")
            notifySpeaking(false, "")
            return
        }
        _fallbackNotice.value = null
        _activeEngineLabel.value = buildNativeLabel(settings?.voiceSelectedNativeName.orEmpty())
        speakNativeInternal(clean)
    }

    fun speakTestPhrase(phrase: String = DEFAULT_TEST_PHRASE) {
        val clean = phrase.trim().ifBlank { DEFAULT_TEST_PHRASE }
        speak(clean)
    }

    fun restoreDefaultVoiceSettings() {
        preferencesRepository?.update {
            it.copy(
                voiceSpeechRate = DEFAULT_SPEECH_RATE,
                voicePitch = DEFAULT_PITCH,
                voiceSelectedNativeName = "",
                voicePreferredMode = "neural_offline"
            )
        }
        tts?.let { applySelectedNativeVoiceAndTuning(it) }
    }

    private fun speakViaNeuralOffline(
        clean: String,
        engine: PiperSherpaEngine,
        manager: VoiceModelManager,
        speechRate: Float
    ) {
        speakJob?.cancel()
        stopAudioOnly()
        speakJob = scope.launch {
            _activeEngineLabel.value = "A preparar Tugão Neural (sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION})…"
            manager.setStatePreparingEngine()
            notifySpeaking(true, clean)

            val result: Result<File> = withTimeoutOrNull(NEURAL_SYNTH_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    val modelDir = manager.getModelDirectory()
                    val nativeStatus = engine.checkNativeLibrary()
                    if (nativeStatus is PiperRuntimeStatus.Unavailable) {
                        return@withContext Result.failure(IllegalStateException(nativeStatus.reason))
                    }

                    // Se o arquivo .tar.bz2 já foi descarregado, preserva-o e extrai por blocos em background
                    val assets = PiperSherpaEngine.findModelAssets(modelDir)
                    if (!assets.allReady) {
                        val extracted = manager.ensureExtracted()
                        if (extracted.isFailure) {
                            return@withContext Result.failure(
                                extracted.exceptionOrNull()
                                    ?: IllegalStateException("Modelo Tugão ainda não está instalado nem extraído.")
                            )
                        }
                    }

                    manager.setStatePreparingEngine()
                    val outFile = File(appContext.cacheDir, "iaii_tugao_${System.currentTimeMillis()}.wav")
                    engine.synthesizeToWavOrFail(
                        text = clean,
                        modelDir = modelDir,
                        speechRate = speechRate,
                        outputFile = outFile
                    )
                }
            } ?: Result.failure(
                IllegalStateException("Tempo limite excedido (${NEURAL_SYNTH_TIMEOUT_MS / 1000}s) ao preparar/sintetizar no motor neural. Interface recuperada.")
            )

            result.onSuccess { wav ->
                _fallbackNotice.value = null
                _activeEngineLabel.value = "Neural Offline (Tugão • sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION})"
                playAudioAsync(wav, clean, isNeural = true)
            }.onFailure { err ->
                val exactError = err.message ?: "Erro desconhecido no motor neural offline."
                _fallbackNotice.value = "$exactError A usar Android TTS Masculino como alternativa."
                _activeEngineLabel.value = "Android TTS Masculino (alternativa)"
                manager.setStateFailure(exactError)
                onSpeechError?.invoke("Motor neural indisponível: $exactError")
                speakNativeInternal(clean)
            }
        }
    }

    private fun speakViaExternalApi(
        clean: String,
        settings: com.example.iaii.storage.UserSettings,
        preset: VoiceProviderPreset
    ) {
        speakJob?.cancel()
        stopAudioOnly()
        speakJob = scope.launch {
            val apiKey = withContext(Dispatchers.IO) {
                secureKeyRepository?.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT).orEmpty()
            }
            if (apiKey.isBlank()) {
                val err = "Voz externa (${preset.displayName}) sem API Key configurada. Adicione a chave nas Definições."
                if (settings.allowAndroidTtsFallback) {
                    onSpeechError?.invoke("$err A usar síntese Android masculina alternativa.")
                    _activeEngineLabel.value = "Android TTS Masculino (fallback)"
                    speakNativeInternal(clean)
                } else {
                    onSpeechError?.invoke(err)
                    notifySpeaking(false, "")
                }
                return@launch
            }
            _fallbackNotice.value = null
            _activeEngineLabel.value = "API Externa (${preset.displayName})"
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
                        playAudioAsync(res.file, clean)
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
                    onSpeechError?.invoke("$baseErr A usar síntese Android masculina alternativa.")
                    _activeEngineLabel.value = "Android TTS Masculino (fallback)"
                    speakNativeInternal(clean)
                } else {
                    onSpeechError?.invoke(baseErr)
                    notifySpeaking(false, "")
                }
            }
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
        sampleText: String = DEFAULT_TEST_PHRASE
    ): String {
        stop()
        if (!preset.supportsExternalTts) {
            return if (preset == VoiceProviderPreset.ANDROID_NATIVE) {
                speakNativeInternal(sampleText)
                "A reproduzir amostra com voz masculina nativa Android."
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
                _activeEngineLabel.value = "API Externa (${preset.displayName})"
                playAudioAsync(res.file, sampleText)
                "A reproduzir voz natural (${preset.displayName})."
            }
            is VoiceSynthesisResult.Error -> {
                withContext(Dispatchers.IO) { outFile.delete() }
                notifySpeaking(false, "")
                res.message
            }
        }
    }

    private fun playAudioAsync(file: File, utteranceText: String, isNeural: Boolean = false) {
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
                        if (isNeural) {
                            piperEngine?.markAudioPlaybackVerified()
                            voiceModelManager?.setStatePlaying(true)
                        }
                        notifySpeaking(true, utteranceText)
                        mp.start()
                    } catch (e: Exception) {
                        val err = "Erro ao iniciar reprodução: ${e.localizedMessage ?: "desconhecido"}"
                        if (isNeural) {
                            piperEngine?.recordPlaybackError(err)
                            voiceModelManager?.setStateFailure(err)
                        }
                        releasePlayer()
                        notifySpeaking(false, "")
                    }
                }
                setOnCompletionListener {
                    releasePlayer()
                    if (isNeural) voiceModelManager?.setStatePlaying(false)
                    notifySpeaking(false, "")
                }
                setOnErrorListener { _, what, extra ->
                    val err = "Falha no leitor de áudio (what=$what, extra=$extra)."
                    if (isNeural) {
                        piperEngine?.recordPlaybackError(err)
                        voiceModelManager?.setStateFailure(err)
                    }
                    releasePlayer()
                    onSpeechError?.invoke("Não foi possível reproduzir o áudio da voz ($what/$extra).")
                    notifySpeaking(false, "")
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
        } catch (e: Exception) {
            val err = "Erro no leitor de voz: ${e.localizedMessage ?: "formato inválido"}"
            if (isNeural) {
                piperEngine?.recordPlaybackError(err)
                voiceModelManager?.setStateFailure(err)
            }
            releasePlayer()
            onSpeechError?.invoke(err)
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
        tts?.let { applySelectedNativeVoiceAndTuning(it) }
        pendingNativeUtterance = message
        notifySpeaking(true, message)
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "iaii_tts_${System.currentTimeMillis()}")
    }

    private fun buildNativeLabel(selectedName: String): String {
        return if (selectedName.isBlank()) {
            "Android TTS Masculino (calibrado)"
        } else {
            "Android TTS (${selectedName.substringAfterLast('-')})"
        }
    }

    fun stop() {
        speakJob?.cancel()
        speakJob = null
        stopAudioOnly()
        voiceModelManager?.setStatePlaying(false)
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
        try {
            piperEngine?.release()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
    }

    companion object {
        const val NEURAL_SYNTH_TIMEOUT_MS = 45_000L
        const val DEFAULT_TEST_PHRASE =
            "Olá, estou pronto. Sou o GG, o teu assistente. Diz-me o que queres fazer e vamos tratar disso."
        const val DEFAULT_SPEECH_RATE = 0.96f
        const val DEFAULT_PITCH = 0.86f

        fun isMaleVoiceName(rawName: String): Boolean {
            val lower = rawName.lowercase()
            return listOf("male", "mascul", "man", "homem", "ptb", "ptd", "ptg", "sfb", "tugao", "duarte", "antonio", "joao", "pedro", "miguel")
                .any { lower.contains(it) } &&
                !listOf("female", "femin", "woman", "mulher", "maria", "ines", "joana", "sofia", "ptf", "sfa")
                    .any { lower.contains(it) }
        }

        fun pickBestMalePortugueseVoice(voices: List<Voice>): Voice? {
            if (voices.isEmpty()) return null
            return voices
                .filter { it.locale?.language?.equals("pt", ignoreCase = true) == true }
                .sortedWith(
                    compareByDescending<Voice> { isMaleVoiceName(it.name) }
                        .thenByDescending { it.locale?.country.equals("PT", ignoreCase = true) || it.locale?.country.equals("MZ", ignoreCase = true) }
                        .thenByDescending { !it.isNetworkConnectionRequired }
                        .thenByDescending { it.quality }
                )
                .firstOrNull()
        }
    }
}
