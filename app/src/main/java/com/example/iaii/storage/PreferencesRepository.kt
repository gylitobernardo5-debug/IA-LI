package com.example.iaii.storage

import android.content.Context
import android.content.SharedPreferences
import com.example.iaii.settings.FloatingButtonPosition
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
    val autoSelectEngine: Boolean = true,
    val autoFallbackEnabled: Boolean = true,
    val manualEngineId: String = "gemini_firebase",
    val floatingPosition: FloatingButtonPosition = FloatingButtonPosition.MIDDLE_RIGHT,
    val floatingX: Int = -1,
    val floatingY: Int = -1,
    val floatingEnabled: Boolean = false,
    val ttsEnabled: Boolean = true,
    val continuousVoiceMode: Boolean = true,
    val autonomousMode: Boolean = true,
    val requireConfirmationForSensitive: Boolean = true,
    val maxNavigationSteps: Int = 10,
    val languageTag: String = "pt-MZ",
    val voiceSilenceTimeoutMs: Long = 2200L,
    val voiceEngineProvider: String = "android_native",
    val voiceEngineBaseUrl: String = "",
    val voiceEngineModel: String = "",
    val voiceEngineVoiceId: String = "",
    val voiceEngineEnabled: Boolean = false,
    val voiceWorkingModelsCsv: String = "",
    val customPrompt: String = "",
    val customPromptEnabled: Boolean = false,
    val allowScreenCaptureOcr: Boolean = false,
    val allowAndroidTtsFallback: Boolean = false,
    val voiceSpeechRate: Float = 0.96f,
    val voicePitch: Float = 0.86f,
    val voiceSelectedNativeName: String = "",
    val voicePreferredMode: String = "neural_offline",
    val preferredAudioInputId: Int = -1,
    val preferredMusicSource: String = "auto",
    val maxRecoveryRetries: Int = 3,
    val voiceNeuralModelId: String = "vits-piper-pt_PT-tugao-medium",
    val voiceSupertonicSpeakerId: Int = 5,
    val cloudflareWorkerUrl: String = "",
    val cloudflareConnectionStatus: String = "Desligado"
)

class PreferencesRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private fun load(): UserSettings {
        val posName = prefs.getString(KEY_FLOAT_POS, FloatingButtonPosition.MIDDLE_RIGHT.name)
        val pos = FloatingButtonPosition.entries.firstOrNull { it.name == posName }
            ?: FloatingButtonPosition.MIDDLE_RIGHT
        return UserSettings(
            autoSelectEngine = prefs.getBoolean(KEY_AUTO_ENGINE, true),
            autoFallbackEnabled = prefs.getBoolean(KEY_AUTO_FALLBACK, true),
            manualEngineId = prefs.getString(KEY_MANUAL_ENGINE, "gemini_firebase") ?: "gemini_firebase",
            floatingPosition = pos,
            floatingX = prefs.getInt(KEY_FLOAT_X, -1),
            floatingY = prefs.getInt(KEY_FLOAT_Y, -1),
            floatingEnabled = prefs.getBoolean(KEY_FLOAT_ENABLED, false),
            ttsEnabled = prefs.getBoolean(KEY_TTS_ENABLED, true),
            continuousVoiceMode = prefs.getBoolean(KEY_CONTINUOUS_VOICE, true),
            autonomousMode = prefs.getBoolean(KEY_AUTONOMOUS_MODE, true),
            requireConfirmationForSensitive = prefs.getBoolean(KEY_CONFIRM_SENSITIVE, true),
            maxNavigationSteps = prefs.getInt(KEY_MAX_STEPS, 10).coerceIn(2, 25),
            languageTag = prefs.getString(KEY_LANG, "pt-MZ") ?: "pt-MZ",
            voiceSilenceTimeoutMs = prefs.getLong(KEY_VOICE_SILENCE_MS, 2200L).coerceIn(1000L, 6000L),
            voiceEngineProvider = prefs.getString(KEY_VOICE_PROVIDER, "android_native") ?: "android_native",
            voiceEngineBaseUrl = prefs.getString(KEY_VOICE_BASE_URL, "") ?: "",
            voiceEngineModel = prefs.getString(KEY_VOICE_MODEL, "") ?: "",
            voiceEngineVoiceId = prefs.getString(KEY_VOICE_ID, "") ?: "",
            voiceEngineEnabled = prefs.getBoolean(KEY_VOICE_ENGINE_ENABLED, false),
            voiceWorkingModelsCsv = prefs.getString(KEY_VOICE_WORKING_MODELS, "") ?: "",
            customPrompt = prefs.getString(KEY_CUSTOM_PROMPT, "") ?: "",
            customPromptEnabled = prefs.getBoolean(KEY_CUSTOM_PROMPT_ENABLED, false),
            allowScreenCaptureOcr = prefs.getBoolean(KEY_ALLOW_SCREEN_CAPTURE_OCR, false),
            allowAndroidTtsFallback = prefs.getBoolean(KEY_ALLOW_ANDROID_TTS_FALLBACK, false),
            voiceSpeechRate = prefs.getFloat(KEY_VOICE_SPEECH_RATE, 0.96f).coerceIn(0.6f, 1.6f),
            voicePitch = prefs.getFloat(KEY_VOICE_PITCH, 0.86f).coerceIn(0.6f, 1.4f),
            voiceSelectedNativeName = prefs.getString(KEY_VOICE_NATIVE_NAME, "") ?: "",
            voicePreferredMode = prefs.getString(KEY_VOICE_PREFERRED_MODE, "neural_offline") ?: "neural_offline",
            preferredAudioInputId = prefs.getInt(KEY_PREFERRED_AUDIO_INPUT, -1),
            preferredMusicSource = prefs.getString(KEY_PREFERRED_MUSIC_SOURCE, "auto") ?: "auto",
            maxRecoveryRetries = prefs.getInt(KEY_MAX_RECOVERY_RETRIES, 3).coerceIn(1, 5),
            voiceNeuralModelId = prefs.getString(KEY_VOICE_NEURAL_MODEL_ID, "vits-piper-pt_PT-tugao-medium")
                ?: "vits-piper-pt_PT-tugao-medium",
            voiceSupertonicSpeakerId = prefs.getInt(KEY_VOICE_SUPERTONIC_SPEAKER_ID, 5).coerceIn(5, 9),
            cloudflareWorkerUrl = prefs.getString(KEY_CLOUDFLARE_WORKER_URL, "") ?: "",
            cloudflareConnectionStatus = prefs.getString(KEY_CLOUDFLARE_CONN_STATUS, "Desligado") ?: "Desligado"
        )
    }

    fun update(transform: (UserSettings) -> UserSettings) {
        val updated = transform(_settings.value)
        prefs.edit()
            .putBoolean(KEY_AUTO_ENGINE, updated.autoSelectEngine)
            .putBoolean(KEY_AUTO_FALLBACK, updated.autoFallbackEnabled)
            .putString(KEY_MANUAL_ENGINE, updated.manualEngineId)
            .putString(KEY_FLOAT_POS, updated.floatingPosition.name)
            .putInt(KEY_FLOAT_X, updated.floatingX)
            .putInt(KEY_FLOAT_Y, updated.floatingY)
            .putBoolean(KEY_FLOAT_ENABLED, updated.floatingEnabled)
            .putBoolean(KEY_TTS_ENABLED, updated.ttsEnabled)
            .putBoolean(KEY_CONTINUOUS_VOICE, updated.continuousVoiceMode)
            .putBoolean(KEY_AUTONOMOUS_MODE, updated.autonomousMode)
            .putBoolean(KEY_CONFIRM_SENSITIVE, updated.requireConfirmationForSensitive)
            .putInt(KEY_MAX_STEPS, updated.maxNavigationSteps.coerceIn(2, 25))
            .putString(KEY_LANG, updated.languageTag)
            .putLong(KEY_VOICE_SILENCE_MS, updated.voiceSilenceTimeoutMs.coerceIn(1000L, 6000L))
            .putString(KEY_VOICE_PROVIDER, updated.voiceEngineProvider)
            .putString(KEY_VOICE_BASE_URL, updated.voiceEngineBaseUrl)
            .putString(KEY_VOICE_MODEL, updated.voiceEngineModel)
            .putString(KEY_VOICE_ID, updated.voiceEngineVoiceId)
            .putBoolean(KEY_VOICE_ENGINE_ENABLED, updated.voiceEngineEnabled)
            .putString(KEY_VOICE_WORKING_MODELS, updated.voiceWorkingModelsCsv)
            .putString(KEY_CUSTOM_PROMPT, updated.customPrompt)
            .putBoolean(KEY_CUSTOM_PROMPT_ENABLED, updated.customPromptEnabled)
            .putBoolean(KEY_ALLOW_SCREEN_CAPTURE_OCR, updated.allowScreenCaptureOcr)
            .putBoolean(KEY_ALLOW_ANDROID_TTS_FALLBACK, updated.allowAndroidTtsFallback)
            .putFloat(KEY_VOICE_SPEECH_RATE, updated.voiceSpeechRate.coerceIn(0.6f, 1.6f))
            .putFloat(KEY_VOICE_PITCH, updated.voicePitch.coerceIn(0.6f, 1.4f))
            .putString(KEY_VOICE_NATIVE_NAME, updated.voiceSelectedNativeName)
            .putString(KEY_VOICE_PREFERRED_MODE, updated.voicePreferredMode)
            .putInt(KEY_PREFERRED_AUDIO_INPUT, updated.preferredAudioInputId)
            .putString(KEY_PREFERRED_MUSIC_SOURCE, updated.preferredMusicSource)
            .putInt(KEY_MAX_RECOVERY_RETRIES, updated.maxRecoveryRetries.coerceIn(1, 5))
            .putString(KEY_VOICE_NEURAL_MODEL_ID, updated.voiceNeuralModelId)
            .putInt(KEY_VOICE_SUPERTONIC_SPEAKER_ID, updated.voiceSupertonicSpeakerId.coerceIn(5, 9))
            .putString(KEY_CLOUDFLARE_WORKER_URL, updated.cloudflareWorkerUrl.trim())
            .putString(KEY_CLOUDFLARE_CONN_STATUS, updated.cloudflareConnectionStatus.trim().ifBlank { "Desligado" })
            .apply()
        _settings.value = updated
    }

    fun saveFloatingCoordinates(x: Int, y: Int) {
        prefs.edit()
            .putInt(KEY_FLOAT_X, x)
            .putInt(KEY_FLOAT_Y, y)
            .apply()
        _settings.value = _settings.value.copy(floatingX = x, floatingY = y)
    }

    private fun normalizeCorrectionKey(raw: String): String =
        raw.trim()
            .lowercase()
            .replace(Regex("""[.,!?;:]+$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    fun saveCommandCorrection(rawTrigger: String, normalizedTarget: String): Boolean {
        val cleanKey = com.example.iaii.navigation.NavigationMemoryManager
            .sanitizeText(normalizeCorrectionKey(rawTrigger)).take(80)
        val cleanTarget = com.example.iaii.navigation.NavigationMemoryManager
            .sanitizeText(normalizedTarget).take(120)
        if (cleanKey.isBlank() || cleanTarget.isBlank()) return false
        if (cleanKey.contains("[REDACTADO]") || cleanTarget.contains("[REDACTADO]")) return false
        val current = getAllCommandCorrections().toMutableMap()
        if (current.size >= MAX_CORRECTIONS && cleanKey !in current) {
            current.remove(current.keys.first())
        }
        current[cleanKey] = cleanTarget
        val json = org.json.JSONObject()
        current.forEach { (k, v) -> json.put(k, v) }
        return prefs.edit().putString(KEY_COMMAND_CORRECTIONS, json.toString()).commit()
    }

    fun getAllCommandCorrections(): Map<String, String> {
        val raw = prefs.getString(KEY_COMMAND_CORRECTIONS, "") ?: ""
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = org.json.JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k, "").trim()
                    if (k.isNotBlank() && v.isNotBlank()) put(k, v)
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun resolveCommandCorrection(rawText: String): String? {
        val key = normalizeCorrectionKey(rawText)
        return getAllCommandCorrections()[key]
    }

    fun clearCommandCorrections(): Boolean {
        return prefs.edit().remove(KEY_COMMAND_CORRECTIONS).commit()
    }

    companion object {
        private const val PREFS_NAME = "iaii_preferences"
        private const val MAX_CORRECTIONS = 80
        private const val KEY_AUTO_ENGINE = "auto_engine"
        private const val KEY_AUTO_FALLBACK = "auto_fallback"
        private const val KEY_MANUAL_ENGINE = "manual_engine_id"
        private const val KEY_FLOAT_POS = "float_position"
        private const val KEY_FLOAT_X = "float_x"
        private const val KEY_FLOAT_Y = "float_y"
        private const val KEY_FLOAT_ENABLED = "float_enabled"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_CONTINUOUS_VOICE = "continuous_voice"
        private const val KEY_AUTONOMOUS_MODE = "autonomous_mode"
        private const val KEY_CONFIRM_SENSITIVE = "confirm_sensitive"
        private const val KEY_MAX_STEPS = "max_nav_steps"
        private const val KEY_LANG = "language_tag"
        private const val KEY_VOICE_SILENCE_MS = "voice_silence_ms"
        private const val KEY_VOICE_PROVIDER = "voice_provider"
        private const val KEY_VOICE_BASE_URL = "voice_base_url"
        private const val KEY_VOICE_MODEL = "voice_model"
        private const val KEY_VOICE_ID = "voice_id"
        private const val KEY_VOICE_ENGINE_ENABLED = "voice_engine_enabled"
        private const val KEY_VOICE_WORKING_MODELS = "voice_working_models"
        private const val KEY_CUSTOM_PROMPT = "custom_prompt"
        private const val KEY_CUSTOM_PROMPT_ENABLED = "custom_prompt_enabled"
        private const val KEY_ALLOW_SCREEN_CAPTURE_OCR = "allow_screen_capture_ocr"
        private const val KEY_ALLOW_ANDROID_TTS_FALLBACK = "allow_android_tts_fallback"
        private const val KEY_VOICE_SPEECH_RATE = "voice_speech_rate"
        private const val KEY_VOICE_PITCH = "voice_pitch"
        private const val KEY_VOICE_NATIVE_NAME = "voice_native_name"
        private const val KEY_VOICE_PREFERRED_MODE = "voice_preferred_mode"
        private const val KEY_PREFERRED_AUDIO_INPUT = "preferred_audio_input"
        private const val KEY_PREFERRED_MUSIC_SOURCE = "preferred_music_source"
        private const val KEY_MAX_RECOVERY_RETRIES = "max_recovery_retries"
        private const val KEY_VOICE_NEURAL_MODEL_ID = "voice_neural_model_id"
        private const val KEY_VOICE_SUPERTONIC_SPEAKER_ID = "voice_supertonic_speaker_id"
        private const val KEY_CLOUDFLARE_WORKER_URL = "cloudflare_worker_url"
        private const val KEY_CLOUDFLARE_CONN_STATUS = "cloudflare_conn_status"
        private const val KEY_COMMAND_CORRECTIONS = "command_corrections_json"
    }
}
