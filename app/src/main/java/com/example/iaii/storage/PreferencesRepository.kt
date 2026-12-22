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
    val manualEngineId: String = "groq",
    val floatingPosition: FloatingButtonPosition = FloatingButtonPosition.MIDDLE_RIGHT,
    val floatingEnabled: Boolean = false,
    val ttsEnabled: Boolean = false,
    val requireConfirmationForSensitive: Boolean = true,
    val maxNavigationSteps: Int = 8,
    val languageTag: String = "pt-MZ"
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
            manualEngineId = prefs.getString(KEY_MANUAL_ENGINE, "groq") ?: "groq",
            floatingPosition = pos,
            floatingEnabled = prefs.getBoolean(KEY_FLOAT_ENABLED, false),
            ttsEnabled = prefs.getBoolean(KEY_TTS_ENABLED, false),
            requireConfirmationForSensitive = prefs.getBoolean(KEY_CONFIRM_SENSITIVE, true),
            maxNavigationSteps = prefs.getInt(KEY_MAX_STEPS, 8).coerceIn(2, 20),
            languageTag = prefs.getString(KEY_LANG, "pt-MZ") ?: "pt-MZ"
        )
    }

    fun update(transform: (UserSettings) -> UserSettings) {
        val updated = transform(_settings.value)
        prefs.edit()
            .putBoolean(KEY_AUTO_ENGINE, updated.autoSelectEngine)
            .putBoolean(KEY_AUTO_FALLBACK, updated.autoFallbackEnabled)
            .putString(KEY_MANUAL_ENGINE, updated.manualEngineId)
            .putString(KEY_FLOAT_POS, updated.floatingPosition.name)
            .putBoolean(KEY_FLOAT_ENABLED, updated.floatingEnabled)
            .putBoolean(KEY_TTS_ENABLED, updated.ttsEnabled)
            .putBoolean(KEY_CONFIRM_SENSITIVE, updated.requireConfirmationForSensitive)
            .putInt(KEY_MAX_STEPS, updated.maxNavigationSteps.coerceIn(2, 20))
            .putString(KEY_LANG, updated.languageTag)
            .apply()
        _settings.value = updated
    }

    companion object {
        private const val PREFS_NAME = "iaii_preferences"
        private const val KEY_AUTO_ENGINE = "auto_engine"
        private const val KEY_AUTO_FALLBACK = "auto_fallback"
        private const val KEY_MANUAL_ENGINE = "manual_engine_id"
        private const val KEY_FLOAT_POS = "float_position"
        private const val KEY_FLOAT_ENABLED = "float_enabled"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_CONFIRM_SENSITIVE = "confirm_sensitive"
        private const val KEY_MAX_STEPS = "max_nav_steps"
        private const val KEY_LANG = "language_tag"
    }
}
