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
import kotlinx.coroutines.channels.Channel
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
    private var streamChannel: Channel<String>? = null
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

        // 4) Voz nativa Android: APENAS por selecção manual explícita do utilizador (nunca fallback automático).
        if (preferredMode == "android_native") {
            _fallbackNotice.value = null
            _activeEngineLabel.value = buildNativeLabel(settings?.voiceSelectedNativeName.orEmpty())
            speakNativeInternal(clean)
            return
        }

        if (settings != null && settings.voiceEngineEnabled && preset == VoiceProviderPreset.GROQ && preferredMode == "external_api") {
            onSpeechError?.invoke("Groq não suporta síntese de voz (TTS) neste endpoint. Selecione Gemini, ElevenLabs, OpenAI ou Neural Offline (Tugão / Supertonic 3).")
            notifySpeaking(false, "")
            return
        }
        val missingNaturalMsg = "Nenhum motor de voz natural está disponível para reprodução agora. Verifica o estado de Tugão, Supertonic 3 ou da API Gemini/Externa na aba Motor de Voz."
        _fallbackNotice.value = missingNaturalMsg
        _activeEngineLabel.value = "Motor natural indisponível (sem fallback automático para Android TTS)"
        onSpeechError?.invoke(missingNaturalMsg)
        notifySpeaking(false, "")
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

    /**
     * Inicia uma sessão de fala progressiva enquanto a resposta de IA ainda está a ser gerada.
     * Utiliza exclusivamente a voz natural seleccionada (Tugão, Supertonic 3 ou API externa),
     * sem nunca mudar automaticamente para o Android TTS.
     */
    fun beginStreamingSpeech(): Long {
        val genId = speechGenerationId.incrementAndGet()
        speakJob?.cancel()
        streamChannel?.close()
        stopAudioOnly()

        val channel = Channel<String>(Channel.UNLIMITED)
        streamChannel = channel

        val settings = preferencesRepository?.settings?.value
        val preferredMode = settings?.voicePreferredMode ?: "neural_offline"
        val preset = settings?.let { VoiceProviderPreset.fromId(it.voiceEngineProvider) }
        val useExternal = settings != null &&
            settings.voiceEngineEnabled &&
            preset != null &&
            preset.supportsExternalTts &&
            (preferredMode == "external_api" || (preferredMode != "android_native" && preferredMode != "neural_offline"))

        if (preferredMode == "android_native") {
            // Modo manual explícito Android TTS: acumula e reproduz via fila nativa.
            val combined = StringBuilder()
            speakJob = scope.launch {
                var started = false
                for (chunk in channel) {
                    if (speechGenerationId.get() != genId) return@launch
                    val clean = chunk.trim()
                    if (clean.isEmpty()) continue
                    if (combined.isNotEmpty()) combined.append(' ')
                    combined.append(clean)
                    if (!started) {
                        started = true
                        _fallbackNotice.value = null
                        _activeEngineLabel.value = buildNativeLabel(settings?.voiceSelectedNativeName.orEmpty())
                    }
                    speakNativeQueuedInternal(clean)
                }
            }
            return genId
        }

        if (useExternal && settings != null && preset != null) {
            speakStreamViaExternalApi(genId, channel, settings, preset)
            return genId
        }

        val engine = piperEngine
        val manager = voiceModelManager
        if (preferredMode == "neural_offline" && engine != null && manager != null) {
            speakStreamViaNeuralOffline(
                genId = genId,
                channel = channel,
                engine = engine,
                manager = manager,
                speechRate = settings?.voiceSpeechRate ?: DEFAULT_SPEECH_RATE,
                preferredModelId = settings?.voiceNeuralModelId ?: VoiceModelCatalog.TUGAO_MODEL_ID,
                supertonicSpeakerId = settings?.voiceSupertonicSpeakerId ?: 5
            )
            return genId
        }

        channel.close()
        return genId
    }

    fun enqueueStreamingChunk(sessionId: Long, text: String) {
        if (speechGenerationId.get() != sessionId) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        streamChannel?.trySend(clean)
    }

    fun finishStreamingSpeech(sessionId: Long) {
        if (speechGenerationId.get() != sessionId) return
        streamChannel?.close()
    }

    private fun speakStreamViaNeuralOffline(
        genId: Long,
        channel: Channel<String>,
        engine: PiperSherpaEngine,
        manager: VoiceModelManager,
        speechRate: Float,
        preferredModelId: String,
        supertonicSpeakerId: Int
    ) {
        speakJob = scope.launch {
            var activeModelId = preferredModelId
            var initializedLabel = false
            var failed = false
            val fullSpoken = StringBuilder()

            suspend fun synthesizeOne(segText: String, modelId: String): Result<File> {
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
                            val outFile = File(appContext.cacheDir, "iaii_st3_stream_${genId}_${System.nanoTime()}.wav")
                            engine.synthesizeSupertonicToWavOrFail(segText, stDir, supertonicSpeakerId, speechRate, outFile)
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
                            val outFile = File(appContext.cacheDir, "iaii_tg_stream_${genId}_${System.nanoTime()}.wav")
                            engine.synthesizeToWavOrFail(segText, tgDir, speechRate, outFile)
                        }
                    }
                } ?: Result.failure(IllegalStateException("Tempo limite excedido no motor neural."))
            }

            val pendingTexts = ArrayDeque<String>()
            var nextPrefetch: kotlinx.coroutines.Deferred<File?>? = null
            var currentChunkText: String? = null
            var currentWav: File? = null

            suspend fun synthWithRecovery(text: String): File? {
                var res = synthesizeOne(text, activeModelId)
                if (res.isFailure && speechGenerationId.get() == genId) {
                    val readyNow = withContext(Dispatchers.IO) {
                        val spec = VoiceModelCatalog.findById(activeModelId) ?: return@withContext false
                        val dir = manager.getModelDirectory(spec)
                        if (spec.architectureType == VoiceModelArchitecture.SUPERTONIC_3) {
                            PiperSherpaEngine.findSupertonicAssets(dir).allReady
                        } else {
                            PiperSherpaEngine.findModelAssets(dir).allReady
                        }
                    }
                    if (readyNow) {
                        withContext(Dispatchers.IO) { runCatching { engine.release() } }
                        res = synthesizeOne(text, activeModelId)
                    }
                }
                if (res.isFailure && speechGenerationId.get() == genId && !initializedLabel) {
                    val otherId = if (activeModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) {
                        VoiceModelCatalog.TUGAO_MODEL_ID
                    } else {
                        VoiceModelCatalog.SUPERTONIC_MODEL_ID
                    }
                    val otherReady = withContext(Dispatchers.IO) {
                        val otherSpec = VoiceModelCatalog.findById(otherId) ?: return@withContext false
                        val dir = manager.getModelDirectory(otherSpec)
                        if (otherSpec.architectureType == VoiceModelArchitecture.SUPERTONIC_3) {
                            PiperSherpaEngine.findSupertonicAssets(dir).allReady
                        } else {
                            PiperSherpaEngine.findModelAssets(dir).allReady
                        }
                    }
                    if (otherReady) {
                        val err = res.exceptionOrNull()?.message.orEmpty()
                        activeModelId = otherId
                        val toName = if (otherId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) "Supertonic 3" else "Tugão"
                        _fallbackNotice.value = "Motor preferido indisponível ($err). A usar $toName como alternativa natural."
                        res = synthesizeOne(text, activeModelId)
                    }
                }
                if (res.isFailure && !initializedLabel) {
                    val exactErr = res.exceptionOrNull()?.message ?: "Erro no motor neural offline."
                    val msg = "Falha no motor natural: $exactErr Resposta mantida em texto sem mudar automaticamente para Android TTS."
                    _fallbackNotice.value = msg
                    _activeEngineLabel.value = "Motor natural (falha — sem fallback Android TTS)"
                    manager.setStateFailure(exactErr)
                    onSpeechError?.invoke(msg)
                    failed = true
                }
                return res.getOrNull()
            }

            try {
                for (incoming in channel) {
                    if (speechGenerationId.get() != genId || failed) return@launch
                    val clean = incoming.trim()
                    if (clean.isEmpty()) continue
                    if (fullSpoken.isNotEmpty()) fullSpoken.append(' ')
                    fullSpoken.append(clean)

                    if (!initializedLabel) {
                        val specLabel = if (activeModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) {
                            val preset = VoiceModelCatalog.supertonicMaleVoices.firstOrNull { it.speakerId == supertonicSpeakerId }
                            "Supertonic 3 ${preset?.code ?: "M1"}"
                        } else {
                            "Tugão Neural"
                        }
                        _activeEngineLabel.value = "A preparar $specLabel…"
                        notifySpeaking(true, clean)
                        val firstWav = synthWithRecovery(clean)
                        if (firstWav == null || speechGenerationId.get() != genId) {
                            firstWav?.delete()
                            return@launch
                        }
                        initializedLabel = true
                        if (activeModelId == preferredModelId) _fallbackNotice.value = null
                        _activeEngineLabel.value = if (activeModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) {
                            val preset = VoiceModelCatalog.supertonicMaleVoices.firstOrNull { it.speakerId == supertonicSpeakerId }
                            "Neural Offline (Supertonic 3 ${preset?.code ?: "M1"})"
                        } else {
                            "Neural Offline (Tugão • sherpa-onnx ${VoiceModelCatalog.SHERPA_ONNX_VERSION})"
                        }
                        currentChunkText = clean
                        currentWav = firstWav
                        // Verifica se já chegou outro chunk enquanto sintetizava o primeiro.
                        while (true) {
                            val extra = channel.tryReceive().getOrNull() ?: break
                            val exClean = extra.trim()
                            if (exClean.isNotEmpty()) pendingTexts.addLast(exClean)
                        }
                        if (pendingTexts.isNotEmpty()) {
                            val nextText = pendingTexts.removeFirst()
                            nextPrefetch = scope.async(Dispatchers.IO) {
                                if (speechGenerationId.get() != genId) null else synthWithRecovery(nextText)
                            }
                            playAudioBlocking(firstWav, currentChunkText.orEmpty(), isNeural = true, clearSpeakingOnEnd = false)
                            currentChunkText = nextText
                            currentWav = nextPrefetch?.await()
                            nextPrefetch = null
                        } else {
                            playAudioBlocking(firstWav, currentChunkText.orEmpty(), isNeural = true, clearSpeakingOnEnd = false)
                            currentWav = null
                        }
                    } else {
                        pendingTexts.addLast(clean)
                        while (pendingTexts.isNotEmpty() && speechGenerationId.get() == genId) {
                            val nextText = pendingTexts.removeFirst()
                            val wav = synthWithRecovery(nextText)
                            if (wav != null && speechGenerationId.get() == genId) {
                                playAudioBlocking(wav, nextText, isNeural = true, clearSpeakingOnEnd = false)
                            }
                        }
                    }
                }
                while (currentWav != null && speechGenerationId.get() == genId) {
                    val wav = currentWav ?: break
                    playAudioBlocking(wav, currentChunkText.orEmpty(), isNeural = true, clearSpeakingOnEnd = false)
                    currentWav = null
                }
                while (pendingTexts.isNotEmpty() && speechGenerationId.get() == genId) {
                    val nextText = pendingTexts.removeFirst()
                    val wav = synthWithRecovery(nextText)
                    if (wav != null && speechGenerationId.get() == genId) {
                        playAudioBlocking(wav, nextText, isNeural = true, clearSpeakingOnEnd = false)
                    }
                }
            } finally {
                nextPrefetch?.cancel()
                if (speechGenerationId.get() == genId) {
                    voiceModelManager?.setStatePlaying(false)
                    notifySpeaking(false, "")
                }
            }
        }
    }

    private fun speakStreamViaExternalApi(
        genId: Long,
        channel: Channel<String>,
        settings: com.example.iaii.storage.UserSettings,
        preset: VoiceProviderPreset
    ) {
        speakJob = scope.launch {
            val apiKey = withContext(Dispatchers.IO) {
                secureKeyRepository?.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT).orEmpty()
            }
            if (speechGenerationId.get() != genId) return@launch
            if (apiKey.isBlank()) {
                val err = "Voz natural (${preset.displayName}) sem API Key configurada. (Sem fallback automático para Android TTS.)"
                _fallbackNotice.value = err
                _activeEngineLabel.value = "${preset.displayName} (sem chave)"
                onSpeechError?.invoke(err)
                notifySpeaking(false, "")
                return@launch
            }
            val fallbackModels = settings.voiceWorkingModelsCsv
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val candidateModels = buildList {
                val primary = settings.voiceEngineModel.trim().ifBlank { preset.defaultModel }
                if (primary.isNotEmpty()) add(primary)
                fallbackModels.forEach { if (it !in this) add(it) }
            }.take(3)

            var activeModel: String? = null
            var lastErrorMsg = "Erro desconhecido na síntese externa."
            _fallbackNotice.value = null
            _activeEngineLabel.value = "API Natural (${preset.displayName})"

            suspend fun synth(text: String, model: String): Pair<VoiceSynthesisResult, File> {
                val outFile = File(appContext.cacheDir, "iaii_ext_stream_${genId}_${System.nanoTime()}.${preset.audioExtension}")
                val res = VoiceApiTester.synthesizeSpeech(
                    preset = preset,
                    baseUrl = settings.voiceEngineBaseUrl,
                    apiKey = apiKey,
                    model = model,
                    voiceId = settings.voiceEngineVoiceId,
                    text = text,
                    outputFile = outFile
                )
                if (res is VoiceSynthesisResult.Error) {
                    withContext(Dispatchers.IO) { outFile.delete() }
                }
                return res to outFile
            }

            try {
                for (incoming in channel) {
                    if (speechGenerationId.get() != genId) return@launch
                    val clean = incoming.trim()
                    if (clean.isEmpty()) continue
                    if (activeModel == null) {
                        notifySpeaking(true, clean)
                        var firstFile: File? = null
                        for (candidate in candidateModels) {
                            if (speechGenerationId.get() != genId) return@launch
                            val (res, _) = synth(clean, candidate)
                            when (res) {
                                is VoiceSynthesisResult.AudioFile -> {
                                    activeModel = candidate
                                    firstFile = res.file
                                    break
                                }
                                is VoiceSynthesisResult.Error -> lastErrorMsg = res.message
                            }
                        }
                        if (activeModel == null || firstFile == null) {
                            val baseErr = "Erro na voz natural (${preset.displayName}): $lastErrorMsg Resposta mantida em texto sem mudar automaticamente para Android TTS."
                            _fallbackNotice.value = baseErr
                            _activeEngineLabel.value = "${preset.displayName} (falha — sem fallback Android TTS)"
                            onSpeechError?.invoke(baseErr)
                            notifySpeaking(false, "")
                            return@launch
                        }
                        playAudioBlocking(firstFile, clean, isNeural = false, clearSpeakingOnEnd = false)
                    } else {
                        val (res, _) = synth(clean, activeModel!!)
                        val audioFile = (res as? VoiceSynthesisResult.AudioFile)?.file
                            ?: (synth(clean, activeModel!!).first as? VoiceSynthesisResult.AudioFile)?.file
                        if (audioFile != null && speechGenerationId.get() == genId) {
                            playAudioBlocking(audioFile, clean, isNeural = false, clearSpeakingOnEnd = false)
                        }
                    }
                }
            } finally {
                if (speechGenerationId.get() == genId) {
                    notifySpeaking(false, "")
                }
            }
        }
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

        val segments = splitIntoSpeechSegments(clean, maxCharsPerSegment = 175, firstSegmentMaxChars = 75)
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

            // Recuperação de sessão e fallback APENAS entre motores naturais (nunca muda silenciosamente para Android TTS).
            var activeModelId = preferredModelId
            var firstRes = synthesizeSegment(segments[0], activeModelId)
            if (firstRes.isFailure && speechGenerationId.get() == genId) {
                // Só tenta recuperar a sessão se os ficheiros do modelo estiverem realmente prontos no disco.
                val localAssetsReady = withContext(Dispatchers.IO) {
                    val spec = VoiceModelCatalog.findById(activeModelId) ?: return@withContext false
                    val dir = manager.getModelDirectory(spec)
                    if (spec.architectureType == VoiceModelArchitecture.SUPERTONIC_3) {
                        PiperSherpaEngine.findSupertonicAssets(dir).allReady
                    } else {
                        PiperSherpaEngine.findModelAssets(dir).allReady
                    }
                }
                if (localAssetsReady) {
                    withContext(Dispatchers.IO) { runCatching { engine.release() } }
                    firstRes = synthesizeSegment(segments[0], activeModelId)
                }
            }
            if (firstRes.isFailure && speechGenerationId.get() == genId) {
                val otherModelId = if (activeModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) {
                    VoiceModelCatalog.TUGAO_MODEL_ID
                } else {
                    VoiceModelCatalog.SUPERTONIC_MODEL_ID
                }
                val otherReady = withContext(Dispatchers.IO) {
                    val otherSpec = VoiceModelCatalog.findById(otherModelId) ?: return@withContext false
                    val otherDir = manager.getModelDirectory(otherSpec)
                    if (otherSpec.architectureType == VoiceModelArchitecture.SUPERTONIC_3) {
                        PiperSherpaEngine.findSupertonicAssets(otherDir).allReady
                    } else {
                        PiperSherpaEngine.findModelAssets(otherDir).allReady
                    }
                }
                if (otherReady) {
                    val firstErr = firstRes.exceptionOrNull()?.message.orEmpty()
                    val fromName = if (activeModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) "Supertonic 3" else "Tugão"
                    val toName = if (otherModelId == VoiceModelCatalog.SUPERTONIC_MODEL_ID) "Supertonic 3" else "Tugão"
                    activeModelId = otherModelId
                    _fallbackNotice.value = "$fromName indisponível ($firstErr). A usar $toName como alternativa natural."
                    firstRes = synthesizeSegment(segments[0], activeModelId)
                }
            }

            if (speechGenerationId.get() != genId) {
                firstRes.getOrNull()?.delete()
                return@launch
            }

            val firstWav = firstRes.getOrNull()
            if (firstWav == null) {
                val exactError = firstRes.exceptionOrNull()?.message ?: "Erro desconhecido no motor neural offline."
                val msg = "Falha no motor natural ($specLabel): $exactError Resposta mostrada em texto sem mudar automaticamente para Android TTS."
                _fallbackNotice.value = msg
                _activeEngineLabel.value = "$specLabel (falha — sem fallback Android TTS)"
                manager.setStateFailure(exactError)
                onSpeechError?.invoke(msg)
                notifySpeaking(false, "")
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
                            ?: if (speechGenerationId.get() == genId) synthesizeSegment(segments[idx + 1], activeModelId).getOrNull() else null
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
        val genId = speechGenerationId.incrementAndGet()
        speakJob?.cancel()
        stopAudioOnly()

        val segments = splitIntoSpeechSegments(clean, maxCharsPerSegment = 175, firstSegmentMaxChars = 75)
        if (segments.isEmpty()) return

        speakJob = scope.launch {
            val apiKey = withContext(Dispatchers.IO) {
                secureKeyRepository?.getApiKey(VoiceApiTester.VOICE_API_KEY_SLOT).orEmpty()
            }
            if (speechGenerationId.get() != genId) return@launch
            if (apiKey.isBlank()) {
                val err = "Voz natural (${preset.displayName}) sem API Key configurada. Adicione a chave na aba Motor de Voz. (Sem fallback automático para Android TTS.)"
                _fallbackNotice.value = err
                _activeEngineLabel.value = "${preset.displayName} (sem chave)"
                onSpeechError?.invoke(err)
                notifySpeaking(false, "")
                return@launch
            }
            _fallbackNotice.value = null
            _activeEngineLabel.value = "API Natural (${preset.displayName})"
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

            suspend fun synthExternalSegment(segText: String, preferredModel: String): Pair<VoiceSynthesisResult, String> {
                val outFile = File(appContext.cacheDir, "iaii_tts_${genId}_${System.nanoTime()}.${preset.audioExtension}")
                val res = VoiceApiTester.synthesizeSpeech(
                    preset = preset,
                    baseUrl = settings.voiceEngineBaseUrl,
                    apiKey = apiKey,
                    model = preferredModel,
                    voiceId = settings.voiceEngineVoiceId,
                    text = segText,
                    outputFile = outFile
                )
                if (res is VoiceSynthesisResult.Error) {
                    withContext(Dispatchers.IO) { outFile.delete() }
                }
                return res to preferredModel
            }

            // Descobre modelo funcional com o primeiro segmento curto para começar a falar imediatamente.
            var winningModel: String? = null
            var firstFile: File? = null
            var lastErrorMsg = "Erro desconhecido na síntese de voz."
            for (modelCandidate in candidateModels) {
                if (speechGenerationId.get() != genId) return@launch
                val (res, used) = synthExternalSegment(segments[0], modelCandidate)
                when (res) {
                    is VoiceSynthesisResult.AudioFile -> {
                        winningModel = used
                        firstFile = res.file
                        break
                    }
                    is VoiceSynthesisResult.Error -> {
                        lastErrorMsg = res.message
                    }
                }
            }

            if (speechGenerationId.get() != genId) {
                firstFile?.delete()
                return@launch
            }

            val activeModel = winningModel
            if (activeModel == null || firstFile == null) {
                val baseErr = "Erro na voz natural (${preset.displayName}): $lastErrorMsg Resposta exibida em texto sem mudar automaticamente para Android TTS."
                _fallbackNotice.value = baseErr
                _activeEngineLabel.value = "${preset.displayName} (falha — sem fallback Android TTS)"
                onSpeechError?.invoke(baseErr)
                notifySpeaking(false, "")
                return@launch
            }

            var currentFile: File? = firstFile
            for (idx in segments.indices) {
                if (speechGenerationId.get() != genId) {
                    currentFile?.delete()
                    return@launch
                }
                val fileToPlay = currentFile ?: break
                val nextDeferred = if (idx + 1 < segments.size) {
                    scope.async(Dispatchers.IO) {
                        if (speechGenerationId.get() != genId) null
                        else {
                            val (nextRes, _) = synthExternalSegment(segments[idx + 1], activeModel)
                            (nextRes as? VoiceSynthesisResult.AudioFile)?.file
                                ?: if (speechGenerationId.get() == genId) {
                                    (synthExternalSegment(segments[idx + 1], activeModel).first as? VoiceSynthesisResult.AudioFile)?.file
                                } else null
                        }
                    }
                } else {
                    null
                }
                val isLast = idx == segments.lastIndex
                playAudioBlocking(fileToPlay, segments[idx], isNeural = false, clearSpeakingOnEnd = isLast)
                currentFile = nextDeferred?.await()
            }
            if (speechGenerationId.get() == genId) {
                notifySpeaking(false, "")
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

    private fun speakNativeQueuedInternal(message: String) {
        if (message.isBlank()) return
        if (!ready || tts == null) {
            pendingNativeUtterance = message
            ensureNativeTtsInitialized()
            return
        }
        tts?.let { applySelectedNativeVoiceAndTuning(it) }
        notifySpeaking(true, message)
        tts?.speak(message, TextToSpeech.QUEUE_ADD, null, "iaii_tts_${System.currentTimeMillis()}")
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
        streamChannel?.close()
        streamChannel = null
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
         * usando um limite menor no primeiro segmento para começar a falar mais cedo sem cortar palavras.
         */
        fun splitIntoSpeechSegments(
            raw: String,
            maxCharsPerSegment: Int = 180,
            firstSegmentMaxChars: Int = maxCharsPerSegment
        ): List<String> {
            val clean = raw.trim().replace(Regex("""\s+"""), " ")
            if (clean.isEmpty()) return emptyList()
            val safeMax = maxCharsPerSegment.coerceAtLeast(40)
            val safeFirstMax = firstSegmentMaxChars.coerceAtLeast(40).coerceAtMost(safeMax)
            val sentenceParts = clean.split(Regex("""(?<=[.!?…;:])\s+"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val output = mutableListOf<String>()
            for (sentence in sentenceParts) {
                val currentLimit = if (output.isEmpty()) safeFirstMax else safeMax
                if (sentence.length <= currentLimit) {
                    output.add(sentence)
                } else {
                    val words = sentence.split(' ')
                    var buffer = StringBuilder()
                    for (word in words) {
                        val limit = if (output.isEmpty()) safeFirstMax else safeMax
                        if (buffer.isNotEmpty() && buffer.length + 1 + word.length > limit) {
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
