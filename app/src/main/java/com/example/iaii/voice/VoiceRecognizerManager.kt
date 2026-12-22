package com.example.iaii.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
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
 * Reconhecimento de voz nativo Android configurado prioritariamente para
 * Português de Moçambique (pt-MZ) com suporte natural a português europeu/brasileiro.
 */
class VoiceRecognizerManager(
    private val context: Context,
    private val onFinalTranscript: (String) -> Unit
) {
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    private val _state = MutableStateFlow<VoiceEvent>(VoiceEvent.Idle)
    val state: StateFlow<VoiceEvent> = _state.asStateFlow()

    val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    fun startListening(languageTag: String = "pt-MZ") {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { startListening(languageTag) }
            return
        }
        if (!isAvailable) {
            _state.value = VoiceEvent.Error(
                "O reconhecimento de voz não está disponível neste dispositivo.",
                -1
            )
            return
        }
        stopInternal()
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                _state.value = VoiceEvent.Listening
            }

            override fun onBeginningOfSpeech() {
                _state.value = VoiceEvent.Listening
            }

            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                val message = mapErrorPt(error)
                _state.value = VoiceEvent.Error(message, error)
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val transcript = matches?.firstOrNull()?.trim().orEmpty()
                if (transcript.isNotEmpty()) {
                    _state.value = VoiceEvent.Final(transcript)
                    onFinalTranscript(transcript)
                } else {
                    _state.value = VoiceEvent.Error("Não foi possível perceber o comando.", 0)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    _state.value = VoiceEvent.Partial(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            _state.value = VoiceEvent.Error(
                "Não foi possível iniciar o microfone em segundo plano: ${e.localizedMessage ?: "verifique permissões"}",
                -2
            )
        }
    }

    fun stop() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { stopInternal() }
            return
        }
        stopInternal()
    }

    private fun stopInternal() {
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            recognizer = null
            if (_state.value is VoiceEvent.Listening || _state.value is VoiceEvent.Partial) {
                _state.value = VoiceEvent.Idle
            }
        }
    }

    fun reset() {
        _state.value = VoiceEvent.Idle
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
}
