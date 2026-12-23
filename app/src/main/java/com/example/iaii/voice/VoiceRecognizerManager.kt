package com.example.iaii.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface VoiceEvent {
    data object Idle : VoiceEvent
    data object Listening : VoiceEvent
    data class Partial(val text: String) : VoiceEvent
    data class Final(val text: String) : VoiceEvent
    data class Error(val message: String, val code: Int) : VoiceEvent
}

/**
 * Reconhecimento de voz nativo Android (pt-MZ / pt-PT / pt-BR) com:
 * 1) Acumulação inteligente de pausas (tempo de silêncio configurável).
 * 2) Modo de escuta contínua real: quando ativado uma vez, permanece ativo após
 *    responder, após períodos de silêncio e em segundo plano até o utilizador desligar.
 * 3) Pausa automática durante síntese de voz (TTS) para evitar eco do próprio assistente.
 */
class VoiceRecognizerManager(
    private val context: Context,
    private val onFinalTranscript: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    private val accumulatedSegments = mutableListOf<String>()
    private var currentSegmentPartial: String = ""
    private var sessionActive: Boolean = false
    private var continuousSessionWanted: Boolean = false
    private var pausedForTts: Boolean = false
    private var commandInProgress: Boolean = false
    private var lastSpokenReplyNorm: String = ""
    private var lastSpokenReplyAtMs: Long = 0L
    private var activeLanguageTag: String = "pt-MZ"
    private var activeSilenceTimeoutMs: Long = DEFAULT_SILENCE_TIMEOUT_MS
    private var lastVoiceTranscript: String = ""
    private var lastSpeechActivityMs: Long = 0L
    private var consecutiveNoMatchCount: Int = 0
    private var consecutiveBusyErrors: Int = 0
    private var sessionStartedMs: Long = 0L

    private val finalizeRunnable = Runnable {
        finalizeSessionInternal()
    }

    private val restartRunnable = Runnable {
        if (sessionActive && !pausedForTts && !commandInProgress) {
            beginRecognizerPass()
        }
    }

    private val continuousResumeRunnable = Runnable {
        if (continuousSessionWanted && !pausedForTts && !commandInProgress && !sessionActive) {
            startPassInternal()
        }
    }

    private val _state = MutableStateFlow<VoiceEvent>(VoiceEvent.Idle)
    val state: StateFlow<VoiceEvent> = _state.asStateFlow()

    private val _continuousActive = MutableStateFlow(false)
    val continuousActive: StateFlow<Boolean> = _continuousActive.asStateFlow()

    val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    fun isSessionActive(): Boolean = sessionActive

    fun isContinuousSessionActive(): Boolean = continuousSessionWanted

    fun lastTranscript(): String = lastVoiceTranscript

    fun startListening(
        languageTag: String = "pt-MZ",
        silenceTimeoutMs: Long = DEFAULT_SILENCE_TIMEOUT_MS,
        continuous: Boolean = false
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { startListening(languageTag, silenceTimeoutMs, continuous) }
            return
        }
        if (!isAvailable) {
            _state.value = VoiceEvent.Error(
                "O reconhecimento de voz não está disponível neste dispositivo.",
                -1
            )
            return
        }
        activeLanguageTag = languageTag.ifBlank { "pt-MZ" }
        activeSilenceTimeoutMs = silenceTimeoutMs.coerceIn(MIN_SILENCE_TIMEOUT_MS, MAX_SILENCE_TIMEOUT_MS)
        continuousSessionWanted = continuous
        _continuousActive.value = continuous
        pausedForTts = false
        consecutiveBusyErrors = 0
        startPassInternal()
    }

    fun recordSpokenReply(text: String) {
        val clean = normalizeForEcho(text)
        if (clean.length >= 6) {
            lastSpokenReplyNorm = clean
            lastSpokenReplyAtMs = System.currentTimeMillis()
        }
    }

    fun pauseForSpeaking() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { pauseForSpeaking() }
            return
        }
        if (!continuousSessionWanted && !sessionActive) return
        pausedForTts = true
        sessionActive = false
        cancelPendingCallbacks()
        accumulatedSegments.clear()
        currentSegmentPartial = ""
        destroyRecognizerOnly()
    }

    fun resumeAfterSpeaking(delayMs: Long = 500L) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { resumeAfterSpeaking(delayMs) }
            return
        }
        pausedForTts = false
        if (continuousSessionWanted && !commandInProgress && !sessionActive) {
            mainHandler.removeCallbacks(continuousResumeRunnable)
            mainHandler.postDelayed(continuousResumeRunnable, delayMs)
        }
    }

    /**
     * Marca um comando como em execução para evitar reiniciar o microfone durante
     * síntese de voz remota ou passos de automação (exceto quando o loop contínuo
     * de vídeos precisar ouvir "PARAR").
     */
    fun notifyCommandStarted() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { notifyCommandStarted() }
            return
        }
        commandInProgress = true
        mainHandler.removeCallbacks(continuousResumeRunnable)
    }

    /**
     * Retoma a escuta contínua após concluir um comando ou após falha transitória.
     */
    fun notifyCommandFinished() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { notifyCommandFinished() }
            return
        }
        commandInProgress = false
        if (continuousSessionWanted && !pausedForTts && !sessionActive) {
            mainHandler.removeCallbacks(continuousResumeRunnable)
            mainHandler.postDelayed(continuousResumeRunnable, 320L)
        }
    }

    private fun startPassInternal() {
        cancelPendingCallbacks()
        destroyRecognizerOnly()
        accumulatedSegments.clear()
        currentSegmentPartial = ""
        consecutiveNoMatchCount = 0
        sessionActive = true
        sessionStartedMs = System.currentTimeMillis()
        lastSpeechActivityMs = sessionStartedMs
        _state.value = VoiceEvent.Listening
        beginRecognizerPass()
    }

    /**
     * Conclui manualmente a frase que está a ser falada e envia-a de imediato.
     */
    fun finishManually() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { finishManually() }
            return
        }
        if (!sessionActive) return
        cancelPendingCallbacks()
        val combined = buildCombinedTranscript()
        if (combined.isNotBlank()) {
            finalizeSessionInternal()
        } else {
            try {
                recognizer?.stopListening()
            } catch (_: Exception) {
                finalizeSessionInternal()
            }
            mainHandler.postDelayed(finalizeRunnable, 450L)
        }
    }

    fun repeatLast(): Boolean {
        val last = lastVoiceTranscript.trim()
        if (last.isEmpty()) return false
        _state.value = VoiceEvent.Final(last)
        onFinalTranscript(last)
        return true
    }

    /**
     * Desliga completamente a escuta (incluindo modo contínuo).
     */
    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { stopInternal(disableContinuous = true) }
            return
        }
        stopInternal(disableContinuous = true)
    }

    fun reset() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { reset() }
            return
        }
        if (!sessionActive && !continuousSessionWanted) {
            _state.value = VoiceEvent.Idle
        }
    }

    private fun beginRecognizerPass() {
        if (!sessionActive || pausedForTts) return
        destroyRecognizerOnly()
        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(context)
        } catch (e: Exception) {
            handleFatalOrRecoverableError(
                SpeechRecognizer.ERROR_SERVER,
                "Erro ao iniciar reconhecimento de voz: ${e.localizedMessage ?: "serviço indisponível"}"
            )
            return
        }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!sessionActive || pausedForTts) return
                consecutiveBusyErrors = 0
                val combined = buildCombinedTranscript()
                _state.value = if (combined.isNotBlank()) {
                    VoiceEvent.Partial(combined)
                } else {
                    VoiceEvent.Listening
                }
            }

            override fun onBeginningOfSpeech() {
                if (!sessionActive || pausedForTts) return
                lastSpeechActivityMs = System.currentTimeMillis()
                consecutiveNoMatchCount = 0
                mainHandler.removeCallbacks(finalizeRunnable)
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (sessionActive && !pausedForTts && rmsdB > VOICE_RMS_THRESHOLD_DB) {
                    lastSpeechActivityMs = System.currentTimeMillis()
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                if (!sessionActive || pausedForTts) return
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        val combined = buildCombinedTranscript()
                        val elapsedSinceSpeech = System.currentTimeMillis() - lastSpeechActivityMs
                        val elapsedTotal = System.currentTimeMillis() - sessionStartedMs
                        if (combined.isNotBlank()) {
                            if (elapsedSinceSpeech >= activeSilenceTimeoutMs) {
                                finalizeSessionInternal()
                            } else {
                                scheduleSilenceFinalizeOrRestart()
                            }
                        } else if (continuousSessionWanted) {
                            // No modo contínuo nunca desiste por silêncio — reinicia silenciosamente!
                            mainHandler.postDelayed(restartRunnable, 260L)
                        } else if (consecutiveNoMatchCount < 2 && elapsedTotal < MAX_INITIAL_WAIT_MS) {
                            consecutiveNoMatchCount++
                            mainHandler.postDelayed(restartRunnable, 160L)
                        } else {
                            sessionActive = false
                            cancelPendingCallbacks()
                            destroyRecognizerOnly()
                            _state.value = VoiceEvent.Error(mapErrorPt(error), error)
                        }
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        val combined = buildCombinedTranscript()
                        if (combined.isNotBlank()) {
                            finalizeSessionInternal()
                        } else if (continuousSessionWanted && consecutiveBusyErrors < 5) {
                            consecutiveBusyErrors++
                            val backoff = (350L * consecutiveBusyErrors).coerceAtMost(2000L)
                            mainHandler.postDelayed(restartRunnable, backoff)
                        } else {
                            handleFatalOrRecoverableError(error, mapErrorPt(error))
                        }
                    }
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        // Permissão em falta não deve entrar em ciclo de retry.
                        stopInternal(disableContinuous = true)
                        _state.value = VoiceEvent.Error(mapErrorPt(error), error)
                    }
                    else -> {
                        handleFatalOrRecoverableError(error, mapErrorPt(error))
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (!sessionActive || pausedForTts) return
                val segment = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (isMeaningfulSpeech(segment)) {
                    appendSegment(segment)
                    currentSegmentPartial = ""
                    lastSpeechActivityMs = System.currentTimeMillis()
                    consecutiveNoMatchCount = 0
                    val combined = buildCombinedTranscript()
                    _state.value = VoiceEvent.Partial(combined)
                    scheduleSilenceFinalizeOrRestart()
                } else {
                    currentSegmentPartial = ""
                    val combined = buildCombinedTranscript()
                    if (combined.isNotBlank()) {
                        scheduleSilenceFinalizeOrRestart()
                    } else if (continuousSessionWanted) {
                        mainHandler.postDelayed(restartRunnable, 260L)
                    } else if (consecutiveNoMatchCount < 2) {
                        consecutiveNoMatchCount++
                        mainHandler.postDelayed(restartRunnable, 160L)
                    } else {
                        sessionActive = false
                        cancelPendingCallbacks()
                        destroyRecognizerOnly()
                        _state.value = VoiceEvent.Error(
                            "Não consegui captar uma frase clara. Tente falar novamente.",
                            0
                        )
                    }
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!sessionActive || pausedForTts) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (isMeaningfulSpeech(partial)) {
                    currentSegmentPartial = partial
                    lastSpeechActivityMs = System.currentTimeMillis()
                    mainHandler.removeCallbacks(finalizeRunnable)
                    _state.value = VoiceEvent.Partial(buildCombinedTranscript())
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLanguageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, activeLanguageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                activeSilenceTimeoutMs
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                (activeSilenceTimeoutMs * 0.8f).toLong().coerceAtLeast(1000L)
            )
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            handleFatalOrRecoverableError(
                -2,
                "Não foi possível iniciar o microfone em segundo plano: ${e.localizedMessage ?: "verifique permissões"}"
            )
        }
    }

    private fun handleFatalOrRecoverableError(code: Int, message: String) {
        if (continuousSessionWanted && code in setOf(
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER,
                SpeechRecognizer.ERROR_AUDIO
            )
        ) {
            sessionActive = false
            cancelPendingCallbacks()
            destroyRecognizerOnly()
            _state.value = VoiceEvent.Listening
            mainHandler.postDelayed(continuousResumeRunnable, 1500L)
            return
        }
        sessionActive = false
        cancelPendingCallbacks()
        destroyRecognizerOnly()
        _state.value = VoiceEvent.Error(message, code)
    }

    private fun scheduleSilenceFinalizeOrRestart() {
        mainHandler.removeCallbacks(finalizeRunnable)
        mainHandler.removeCallbacks(restartRunnable)
        val elapsed = System.currentTimeMillis() - lastSpeechActivityMs
        val remaining = (activeSilenceTimeoutMs - elapsed).coerceAtLeast(0L)
        if (remaining == 0L || System.currentTimeMillis() - sessionStartedMs >= MAX_TOTAL_SESSION_MS) {
            finalizeSessionInternal()
        } else {
            mainHandler.postDelayed(finalizeRunnable, remaining)
            if (remaining > 350L) {
                mainHandler.postDelayed(restartRunnable, 180L)
            }
        }
    }

    private fun finalizeSessionInternal() {
        if (!sessionActive) return
        sessionActive = false
        cancelPendingCallbacks()
        if (isMeaningfulSpeech(currentSegmentPartial)) {
            appendSegment(currentSegmentPartial)
            currentSegmentPartial = ""
        }
        val finalPhrase = buildCombinedTranscript().trim()
        accumulatedSegments.clear()
        destroyRecognizerOnly()
        if (isMeaningfulSpeech(finalPhrase)) {
            if (isLikelyEchoOfReply(finalPhrase, lastSpokenReplyNorm, lastSpokenReplyAtMs, System.currentTimeMillis())) {
                // Ignora eco acidental da própria voz do assistente e continua a ouvir!
                if (continuousSessionWanted && !pausedForTts && !commandInProgress) {
                    mainHandler.postDelayed(continuousResumeRunnable, 300L)
                }
                return
            }
            lastVoiceTranscript = finalPhrase
            _state.value = VoiceEvent.Final(finalPhrase)
            onFinalTranscript(finalPhrase)
            // Em modo contínuo, se o comando não desligar a escuta, será retomada
            // via notifyCommandFinished() ou após o TTS concluir.
            if (continuousSessionWanted && !pausedForTts && !commandInProgress) {
                mainHandler.removeCallbacks(continuousResumeRunnable)
                mainHandler.postDelayed(continuousResumeRunnable, 2200L)
            }
        } else if (continuousSessionWanted && !pausedForTts && !commandInProgress) {
            mainHandler.postDelayed(continuousResumeRunnable, 300L)
        } else {
            _state.value = VoiceEvent.Error("Nenhuma frase válida detetada. Tente novamente.", 0)
        }
    }

    private fun appendSegment(segment: String) {
        val clean = segment.trim()
        if (clean.isEmpty()) return
        val last = accumulatedSegments.lastOrNull()
        if (last != null && last.equals(clean, ignoreCase = true)) {
            return
        }
        if (last != null && clean.startsWith(last, ignoreCase = true)) {
            accumulatedSegments[accumulatedSegments.lastIndex] = clean
        } else {
            accumulatedSegments.add(clean)
        }
    }

    private fun buildCombinedTranscript(): String {
        val base = accumulatedSegments.joinToString(" ").trim()
        val partial = currentSegmentPartial.trim()
        return when {
            base.isEmpty() -> partial
            partial.isEmpty() -> base
            base.endsWith(partial, ignoreCase = true) -> base
            else -> "$base $partial"
        }.replace(Regex("\\s+"), " ").trim()
    }

    private fun stopInternal(disableContinuous: Boolean) {
        sessionActive = false
        pausedForTts = false
        commandInProgress = false
        if (disableContinuous) {
            continuousSessionWanted = false
            _continuousActive.value = false
        }
        cancelPendingCallbacks()
        accumulatedSegments.clear()
        currentSegmentPartial = ""
        destroyRecognizerOnly()
        if (_state.value is VoiceEvent.Listening || _state.value is VoiceEvent.Partial) {
            _state.value = VoiceEvent.Idle
        }
    }

    private fun destroyRecognizerOnly() {
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            recognizer = null
        }
    }

    private fun cancelPendingCallbacks() {
        mainHandler.removeCallbacks(finalizeRunnable)
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(continuousResumeRunnable)
    }

    private fun mapErrorPt(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Erro ao captar áudio do microfone."
        SpeechRecognizer.ERROR_CLIENT -> "Operação de voz cancelada."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Permissão de microfone em falta."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Sem ligação para reconhecimento de voz online."
        SpeechRecognizer.ERROR_NO_MATCH -> "Não consegui reconhecer a frase. Tente falar novamente."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Reconhecimento de voz ocupado. Aguarde um momento."
        SpeechRecognizer.ERROR_SERVER -> "Serviço de reconhecimento de voz indisponível."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Nenhuma voz detetada."
        else -> "Falha no reconhecimento de voz (código $code)."
    }

    companion object {
        const val DEFAULT_SILENCE_TIMEOUT_MS = 2200L
        const val MIN_SILENCE_TIMEOUT_MS = 1000L
        const val MAX_SILENCE_TIMEOUT_MS = 6000L
        private const val MAX_INITIAL_WAIT_MS = 12_000L
        private const val MAX_TOTAL_SESSION_MS = 60_000L
        private const val VOICE_RMS_THRESHOLD_DB = 4.5f

        fun isMeaningfulSpeech(raw: String): Boolean {
            val lettersOrDigits = raw.count { it.isLetterOrDigit() }
            return lettersOrDigits >= 2
        }

        fun mergeSegments(segments: List<String>): String {
            val result = mutableListOf<String>()
            segments.forEach { raw ->
                val clean = raw.trim()
                if (!isMeaningfulSpeech(clean)) return@forEach
                val prev = result.lastOrNull()
                if (prev != null && prev.equals(clean, ignoreCase = true)) {
                    return@forEach
                } else if (prev != null && clean.startsWith(prev, ignoreCase = true)) {
                    result[result.lastIndex] = clean
                } else {
                    result.add(clean)
                }
            }
            return result.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        }

        fun normalizeForEcho(raw: String): String {
            return raw.lowercase()
                .replace(Regex("[^a-z0-9áàâãéèêíìóòôõúùç ]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        /**
         * Protege contra auto-reconhecimento quando o microfone retoma logo após a
         * resposta falada (TTS) do assistente.
         */
        fun isLikelyEchoOfReply(
            transcript: String,
            lastReplyNormalized: String,
            lastReplyAtMs: Long,
            nowMs: Long,
            windowMs: Long = 12_000L
        ): Boolean {
            if (lastReplyNormalized.length < 6) return false
            if (nowMs - lastReplyAtMs > windowMs) return false
            val tNorm = normalizeForEcho(transcript)
            if (tNorm.length < 6) return false
            // Nunca bloquear comandos de paragem imediata!
            if (tNorm in setOf("para", "parar", "stop", "chega", "basta", "cancela", "cancelar", "desliga o microfone")) {
                return false
            }
            if (lastReplyNormalized.contains(tNorm) || tNorm.contains(lastReplyNormalized)) {
                return true
            }
            val tWords = tNorm.split(' ').filter { it.length >= 3 }.toSet()
            val rWords = lastReplyNormalized.split(' ').filter { it.length >= 3 }.toSet()
            if (tWords.size < 2 || rWords.isEmpty()) return false
            val overlap = tWords.intersect(rWords).size.toFloat() / tWords.size.toFloat()
            return overlap >= 0.72f
        }
    }
}
