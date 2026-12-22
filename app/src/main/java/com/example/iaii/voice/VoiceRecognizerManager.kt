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
 * Reconhecimento de voz nativo Android configurado para Português de Moçambique (pt-MZ)
 * com acumulação inteligente de pausas: só conclui e envia o comando após o tempo de
 * silêncio configurado pelo utilizador ou quando o utilizador carrega em "Concluir".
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
    private var activeLanguageTag: String = "pt-MZ"
    private var activeSilenceTimeoutMs: Long = DEFAULT_SILENCE_TIMEOUT_MS
    private var lastVoiceTranscript: String = ""
    private var lastSpeechActivityMs: Long = 0L
    private var consecutiveNoMatchCount: Int = 0
    private var sessionStartedMs: Long = 0L

    private val finalizeRunnable = Runnable {
        finalizeSessionInternal()
    }

    private val restartRunnable = Runnable {
        if (sessionActive) {
            beginRecognizerPass()
        }
    }

    private val _state = MutableStateFlow<VoiceEvent>(VoiceEvent.Idle)
    val state: StateFlow<VoiceEvent> = _state.asStateFlow()

    val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    fun isSessionActive(): Boolean = sessionActive

    fun lastTranscript(): String = lastVoiceTranscript

    fun startListening(
        languageTag: String = "pt-MZ",
        silenceTimeoutMs: Long = DEFAULT_SILENCE_TIMEOUT_MS
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { startListening(languageTag, silenceTimeoutMs) }
            return
        }
        if (!isAvailable) {
            _state.value = VoiceEvent.Error(
                "O reconhecimento de voz não está disponível neste dispositivo.",
                -1
            )
            return
        }
        cancelPendingCallbacks()
        destroyRecognizerOnly()

        activeLanguageTag = languageTag.ifBlank { "pt-MZ" }
        activeSilenceTimeoutMs = silenceTimeoutMs.coerceIn(MIN_SILENCE_TIMEOUT_MS, MAX_SILENCE_TIMEOUT_MS)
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
            // Dá um instante para receber o último onResults antes de encerrar.
            try {
                recognizer?.stopListening()
            } catch (_: Exception) {
                finalizeSessionInternal()
            }
            mainHandler.postDelayed(finalizeRunnable, 450L)
        }
    }

    /**
     * Repete o último comando reconhecido caso seja útil ao utilizador.
     */
    fun repeatLast(): Boolean {
        val last = lastVoiceTranscript.trim()
        if (last.isEmpty()) return false
        _state.value = VoiceEvent.Final(last)
        onFinalTranscript(last)
        return true
    }

    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { stopInternal() }
            return
        }
        stopInternal()
    }

    fun reset() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { reset() }
            return
        }
        if (!sessionActive) {
            _state.value = VoiceEvent.Idle
        }
    }

    private fun beginRecognizerPass() {
        if (!sessionActive) return
        destroyRecognizerOnly()
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (!sessionActive) return
                val combined = buildCombinedTranscript()
                _state.value = if (combined.isNotBlank()) {
                    VoiceEvent.Partial(combined)
                } else {
                    VoiceEvent.Listening
                }
            }

            override fun onBeginningOfSpeech() {
                if (!sessionActive) return
                lastSpeechActivityMs = System.currentTimeMillis()
                consecutiveNoMatchCount = 0
                mainHandler.removeCallbacks(finalizeRunnable)
            }

            override fun onRmsChanged(rmsdB: Float) {
                // Pequena proteção contra ruído constante: só regista voz clara acima de limiar.
                if (sessionActive && rmsdB > VOICE_RMS_THRESHOLD_DB) {
                    lastSpeechActivityMs = System.currentTimeMillis()
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                if (!sessionActive) return
                // Não conclui aqui: espera onResults para acumular e aplicar silêncio.
            }

            override fun onError(error: Int) {
                if (!sessionActive) return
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
                    else -> {
                        val combined = buildCombinedTranscript()
                        if (combined.isNotBlank() && error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                            finalizeSessionInternal()
                        } else {
                            sessionActive = false
                            cancelPendingCallbacks()
                            destroyRecognizerOnly()
                            _state.value = VoiceEvent.Error(mapErrorPt(error), error)
                        }
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (!sessionActive) return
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
                if (!sessionActive) return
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
                (activeSilenceTimeoutMs * 0.75f).toLong().coerceAtLeast(900L)
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                1200L
            )
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            sessionActive = false
            cancelPendingCallbacks()
            destroyRecognizerOnly()
            _state.value = VoiceEvent.Error(
                "Não foi possível iniciar o microfone em segundo plano: ${e.localizedMessage ?: "verifique permissões"}",
                -2
            )
        }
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
            // Reabre uma nova passagem de escuta caso o utilizador retome antes do timeout.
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
        destroyRecognizerOnly()
        if (isMeaningfulSpeech(finalPhrase)) {
            lastVoiceTranscript = finalPhrase
            _state.value = VoiceEvent.Final(finalPhrase)
            onFinalTranscript(finalPhrase)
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
        // Evita duplicar se o reconhecedor reenviar prefixo igual ao segmento anterior.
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

    private fun stopInternal() {
        sessionActive = false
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

        /**
         * Protege contra ruídos isolados, pontuação ou sílabas vazias.
         */
        fun isMeaningfulSpeech(raw: String): Boolean {
            val lettersOrDigits = raw.count { it.isLetterOrDigit() }
            return lettersOrDigits >= 2
        }

        /**
         * Junta segmentos evitando repetições óbvias.
         */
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
    }
}
