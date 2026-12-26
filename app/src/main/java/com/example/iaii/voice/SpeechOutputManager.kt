package com.example.iaii.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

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
    private val speechGenerationId = AtomicLong(0L)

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

        // 3) Modo neural offline (Supertonic 3 INT8 ou Tugão via sherpa-onnx v1.13.8)
        if (preferredMode == "neural_offline") {
            val engine = piperEngine
            val manager = voiceModelManager
            if (engine != null && manager != null) {
                speakViaNeuralOffline(
                    clean = clean,
                    engine = engine,
                    manager = manager,
                    speechRate = settings?.voiceSpeechRate ?: DEFAULT_SPEECH_RATE,
                    preferredModelId = settings?.voiceNeuralModelId ?: VoiceModelCatalog.TUGAO_MODEL_ID,
                    supertonicSpeakerId = settings?.voiceSupertonicSpeakerId ?: 5
                )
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

    /**
     * Permite ouvir uma amostra real de um modelo neural (Supertonic M1–M5 ou Tugão) antes de escolher.
     */
    fun previewVoiceStyle(
        modelId: String,
        supertonicSpeakerId: Int = 5,
        sampleText: String = DEFAULT_TEST_PHRASE
    ) {
        val engine = piperEngine
        val manager = voiceModelManager
        if (engine == null || manager == null) {
            speak(sampleText)
            return
        }
        val speechRate = preferencesRepository?.settings?.value?.voiceSpeechRate ?: DEFAULT_SPEECH_RATE
        speakViaNeuralOffline(
            clean = sampleText.trim().ifBlank { DEFAULT_TEST_PHRASE },
            engine = engine,
            manager = manager,
            speechRate = speechRate,
            preferredModelId = modelId,
            supertonicSpeakerId = supertonicSpeakerId
        )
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
                voicePreferredMode = "neural_offline",
                voiceNeuralModelId = VoiceModelCatalog.TUGAO_MODEL_ID,
                voiceSupertonicSpeakerId = 5
            )
        }
        tts?.let { applySelectedNativeVoiceAndTuning(it) }
    }

    private fun checkMediaVolumeAndRouteHint(): String {
        return runCatching {
            val audioMgr = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return ""
            val vol = audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC)
            val route = readBestAudioRouteLabel(audioMgr)
            if (vol == 0) {
                "Volume de multimédia no zero ($route)."
            } else {
                ""
            }
        }.getOrDefault("")
    }

    private fun readBestAudioRouteLabel(audioMgr: AudioManager): String {
        val outputs = runCatching { audioMgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty()
        return when {
            outputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            } -> "Bluetooth"
            outputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            } -> "Auriculares"
            else -> "Altifalante"
        }
    }

    private fun speakViaNeuralOffline(
        clean: String,
        engine: PiperSherpaEngine,
        manager: VoiceModelManager,
        speechRate: Float,
        preferredModelId: String = VoiceModelCatalog.TUGAO_MODEL_ID,
        supertonicSpeakerId: Int = 5
    ) {
        val genId = speechGenerationId.incrementAndGet()
        speakJob?.cancel()
        stopAudioOnly()

        val volWarning = checkMediaVolumeAndRouteHint()
        if (volWarning.isNotBlank()) {
            onSpeechError?.invoke(volWarning)
        }

        val segments = splitIntoSpeechSegments(clean, maxCharsPerSegment = 180)
        if (segments.isEmpty()) return

        speakJob = scope.launch {
            val trySupertonic = preferredModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID
            val specLabel = if (trySupertonic) {
                val preset = VoiceModelCatalog.supertonicMaleVoices.firstOrNull { it.speakerId == supertonicSpeakerId }
                "Supertonic 3 ${preset?.code ?: "M1"}"
            } else {
                "Tugão Neural"
            }

            _activeEngineLabel.value = "A preparar $specLabel (sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION})…"
            manager.setStatePreparingEngine()
            notifySpeaking(true, clean)

            suspend fun synthesizeSegment(segText: String, modelId: String): Result<File> {
                return withTimeoutOrNull(NEURAL_SYNTH_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        val nativeStatus = engine.checkNativeLibrary()
                        if (nativeStatus is PiperRuntimeStatus.Unavailable) {
                            return@withContext Result.failure(IllegalStateException(nativeStatus.reason))
                        }
                        if (modelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) {
                            val stSpec = VoiceModelCatalog.supertonicModel
                            val stDir = manager.getModelDirectory(stSpec)
                            if (!PiperSherpaEngine.findSupertonicAssets(stDir).allReady) {
                                val ext = manager.ensureExtracted(stSpec)
                                if (ext.isFailure) {
                                    return@withContext Result.failure(
                                        ext.exceptionOrNull()
                                            ?: IllegalStateException("Supertonic 3 ainda não está instalado.")
                                    )
                                }
                            }
                            val outFile = File(appContext.cacheDir, "iaii_st3_${genId}_${System.nanoTime()}.wav")
                            engine.synthesizeSupertonicToWavOrFail(
                                text = segText,
                                modelDir = stDir,
                                speakerId = supertonicSpeakerId,
                                speechRate = speechRate,
                                outputFile = outFile
                            )
                        } else {
                            val tgDir = manager.getModelDirectory(VoiceModelCatalog.defaultModel)
                            if (!PiperSherpaEngine.findModelAssets(tgDir).allReady) {
                                val ext = manager.ensureExtracted(VoiceModelCatalog.defaultModel)
                                if (ext.isFailure) {
                                    return@withContext Result.failure(
                                        ext.exceptionOrNull()
                                            ?: IllegalStateException("Modelo Tugão ainda não está instalado nem extraído.")
                                    )
                                }
                            }
                            val outFile = File(appContext.cacheDir, "iaii_tugao_${genId}_${System.nanoTime()}.wav")
                            engine.synthesizeToWavOrFail(
                                text = segText,
                                modelDir = tgDir,
                                speechRate = speechRate,
                                outputFile = outFile
                            )
                        }
                    }
                } ?: Result.failure(
                    IllegalStateException("Tempo limite excedido (${NEURAL_SYNTH_TIMEOUT_MS / 1000}s) no motor neural.")
                )
            }

            // Pipeline ordenado com fallback honesto: Supertonic 3 -> Tugão -> Android TTS Masculino
            var activeModelId = preferredModelId
            var firstRes = synthesizeSegment(segments[0], activeModelId)
            if (firstRes.isFailure && trySupertonic) {
                val superErr = firstRes.exceptionOrNull()?.message.orEmpty()
                activeModelId = VoiceModelCatalog.TUGAO_MODEL_ID
                _fallbackNotice.value = "Supertonic 3 indisponível ($superErr). A usar Tugão como alternativa."
                firstRes = synthesizeSegment(segments[0], activeModelId)
            }

            if (speechGenerationId.get() != genId) {
                firstRes.getOrNull()?.delete()
                return@launch
            }

            val firstWav = firstRes.getOrNull()
            if (firstWav == null) {
                val exactError = firstRes.exceptionOrNull()?.message ?: "Erro desconhecido no motor neural offline."
                _fallbackNotice.value = "$exactError A usar Android TTS Masculino como alternativa."
                _activeEngineLabel.value = "Android TTS Masculino (alternativa)"
                manager.setStateFailure(exactError)
                onSpeechError?.invoke("Motor neural indisponível: $exactError")
                speakNativeInternal(clean)
                return@launch
            }

            val activeLabel = if (activeModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) {
                val preset = VoiceModelCatalog.supertonicMaleVoices.firstOrNull { it.speakerId == supertonicSpeakerId }
                "Neural Offline (Supertonic 3 ${preset?.code ?: "M1"})"
            } else {
                "Neural Offline (Tugão • sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION})"
            }
            if (activeModelId == preferredModelId) {
                _fallbackNotice.value = null
            }
            _activeEngineLabel.value = activeLabel

            // Reprodução progressiva ordenada: enquanto segmento i toca, sintetiza segmento i+1 em fundo
            var currentWav: File? = firstWav
            for (idx in segments.indices) {
                if (speechGenerationId.get() != genId) {
                    currentWav?.delete()
                    return@launch
                }
                val wavToPlay = currentWav ?: break
                val nextDeferred = if (idx + 1 < segments.size) {
                    scope.async(Dispatchers.IO) {
                        if (speechGenerationId.get() != genId) null
                        else synthesizeSegment(segments[idx + 1], activeModelId).getOrNull()
                    }
                } else {
                    null
                }

                val isLast = idx == segments.lastIndex
                playAudioBlocking(wavToPlay, segments[idx], isNeural = true, clearSpeakingOnEnd = isLast)
                currentWav = nextDeferred?.await()
            }
            if (speechGenerationId.get() == genId) {
                voiceModelManager?.setStatePlaying(false)
                notifySpeaking(false, "")
            }
        }
    }

    private suspend fun playAudioBlocking(
        file: File,
        utteranceText: String,
        isNeural: Boolean,
        clearSpeakingOnEnd: Boolean
    ) = suspendCancellableCoroutine { cont ->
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
                    if (!cont.isActive) {
                        releasePlayer()
                        return@setOnPreparedListener
                    }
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
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                setOnCompletionListener {
                    releasePlayer()
                    if (clearSpeakingOnEnd) {
                        if (isNeural) voiceModelManager?.setStatePlaying(false)
                        notifySpeaking(false, "")
                    }
                    if (cont.isActive) cont.resume(Unit)
                }
                setOnErrorListener { _, what, extra ->
                    val err = "Falha no leitor de áudio (what=$what, extra=$extra)."
                    if (isNeural) {
                        piperEngine?.recordPlaybackError(err)
                        voiceModelManager?.setStateFailure(err)
                    }
                    releasePlayer()
                    onSpeechError?.invoke("Não foi possível reproduzir o áudio da voz ($what/$extra).")
                    if (cont.isActive) cont.resume(Unit)
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
            cont.invokeOnCancellation {
                releasePlayer()
            }
        } catch (e: Exception) {
            val err = "Erro no leitor de voz: ${e.localizedMessage ?: "formato inválido"}"
            if (isNeural) {
                piperEngine?.recordPlaybackError(err)
                voiceModelManager?.setStateFailure(err)
            }
            releasePlayer()
            onSpeechError?.invoke(err)
            if (cont.isActive) cont.resume(Unit)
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
        speechGenerationId.incrementAndGet()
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

        /**
         * Divide texto em frases/segmentos curtos e ordenados para síntese progressiva de baixa latência,
         * sem cortar palavras a meio nem misturar respostas.
         */
        fun splitIntoSpeechSegments(raw: String, maxCharsPerSegment: Int = 180): List<String> {
            val clean = raw.trim().replace(Regex("""\s+"""), " ")
            if (clean.isEmpty()) return emptyList()
            val safeMax = maxCharsPerSegment.coerceAtLeast(40)
            val sentenceParts = clean.split(Regex("""(?<=[.!?…;:])\s+"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val output = mutableListOf<String>()
            for (sentence in sentenceParts) {
                if (sentence.length <= safeMax) {
                    output.add(sentence)
                } else {
                    val words = sentence.split(' ')
                    var buffer = StringBuilder()
                    for (word in words) {
                        if (buffer.isNotEmpty() && buffer.length + 1 + word.length > safeMax) {
                            output.add(buffer.toString())
                            buffer = StringBuilder()
                        }
                        if (buffer.isNotEmpty()) buffer.append(' ')
                        buffer.append(word)
                    }
                    if (buffer.isNotEmpty()) output.add(buffer.toString())
                }
            }
            return output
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
