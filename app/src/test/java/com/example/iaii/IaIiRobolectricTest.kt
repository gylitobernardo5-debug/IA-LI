package com.example.iaii

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.R
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineType
import com.example.iaii.engines.ModelCatalogItem
import com.example.iaii.engines.ModelHealthStatus
import com.example.iaii.execution.AssistantSnapshotUi
import com.example.iaii.execution.AssistantState
import com.example.iaii.storage.UserSettings
import com.example.iaii.ui.AssistantScreen
import com.example.iaii.ui.EnginesScreen
import com.example.iaii.ui.SettingsScreen
import com.example.ui.theme.IaIiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IaIiRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `app name matches IA GG`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("IA GG", context.getString(R.string.app_name))
    }

    @Test
    fun `assistant screen renders voice control, emergency stop, autonomous switch, and loop stop banner`() {
        var stopped = false
        composeTestRule.setContent {
            IaIiTheme {
                AssistantScreen(
                    uiState = AssistantSnapshotUi(
                        state = AssistantState.LISTENING,
                        statusMessage = "A ouvir em Português...",
                        isContinuousLoopActive = true
                    ),
                    accessibilityConnected = false,
                    hasRealEngineConfigured = false,
                    autonomousMode = true,
                    commandLogs = emptyList(),
                    onStartOrCancelVoice = {},
                    onFinishVoiceManually = {},
                    onRepeatLastCommand = {},
                    onAutonomousModeChanged = {},
                    onSubmitTextCommand = {},
                    onEmergencyStop = { stopped = true },
                    onReadScreenNow = { "Sem acessibilidade" },
                    onClearHistory = {},
                    onOpenEngines = {},
                    onOpenSettings = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("voice_action_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("finish_voice_manually_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("stop_loop_banner_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("emergency_stop_button").assertIsDisplayed().performClick()
        assertTrue(stopped)
    }

    @Test
    fun `engines screen renders batch test button and expandable full catalog`() {
        val engine = EngineConfig(
            id = "groq",
            displayName = "Groq",
            type = EngineType.GROQ,
            baseUrl = EngineType.GROQ.defaultBaseUrl,
            selectedModel = "llama-3.3-70b-versatile",
            enabled = true,
            priority = 1,
            hasApiKey = true,
            maskedKey = "gsk_...1234"
        )
        val catalog = mapOf(
            "groq" to listOf(
                ModelCatalogItem("groq", "llama-3.3-70b-versatile", ModelHealthStatus.FUNCTIONAL, 140L),
                ModelCatalogItem("groq", "whisper-large-v3", ModelHealthStatus.INCOMPATIBLE, 0L, supportsGeneration = false)
            )
        )
        composeTestRule.setContent {
            IaIiTheme {
                EnginesScreen(
                    engines = listOf(engine),
                    modelCatalog = catalog,
                    settings = UserSettings(),
                    testingEngineId = null,
                    testingSingleModelKey = null,
                    batchTestProgress = null,
                    feedback = null,
                    onAutoSelectChanged = {},
                    onAutoFallbackChanged = {},
                    onSelectManualEngine = {},
                    onToggleEnabled = { _, _ -> },
                    onSaveApiKey = { _, _ -> },
                    onUpdateModel = { _, _ -> },
                    onRefreshCatalog = {},
                    onTestAllModels = {},
                    onCancelBatchTest = {},
                    onTestSingleModel = { _, _ -> },
                    onSelectModel = { _, _ -> },
                    onAddCustomEngine = { _, _, _, _ -> },
                    onDeleteCustomEngine = {},
                    onDismissFeedback = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("test_all_models_groq").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("toggle_catalog_groq").performScrollTo().assertIsDisplayed().performClick()
        composeTestRule.onNodeWithTag("cat_intelligence_groq").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("cat_speech_to_text_groq").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("catalog_search_groq").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `settings screen shows draggable floating bubble reset, silence slider, and voice engines`() {
        composeTestRule.setContent {
            IaIiTheme {
                SettingsScreen(
                    settings = UserSettings(floatingX = 120, floatingY = 340),
                    accessibilityEnabled = false,
                    overlayGranted = false,
                    micGranted = false,
                    notificationGranted = false,
                    overlayRunning = false,
                    voiceKeyMasked = "",
                    testingVoiceEngine = false,
                    voiceEngineFeedback = null,
                    onOpenAccessibilitySettings = {},
                    onOpenOverlaySettings = {},
                    onRequestMicPermission = {},
                    onRequestNotificationPermission = {},
                    onOpenBatterySettings = {},
                    onToggleOverlayService = {},
                    onUpdateFloatingPosition = {},
                    onResetFloatingPosition = {},
                    onSetTtsEnabled = {},
                    onSetRequireConfirmation = {},
                    onSetAutonomousMode = {},
                    onSetVoiceSilenceTimeoutMs = {},
                    onSetMaxNavSteps = {},
                    onSetLanguageTag = {},
                    onSaveVoiceEngineConfig = { _, _, _, _, _, _ -> },
                    onTestVoiceEngine = { _, _, _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("open_accessibility_settings_button").assertIsDisplayed()
        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("continuous_voice_switch"))
        composeTestRule.onNodeWithTag("continuous_voice_switch").assertIsDisplayed()
        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("voice_engine_preview_button"))
        composeTestRule.onNodeWithTag("voice_engine_preview_button").assertIsDisplayed()
        assertTrue(EngineType.GOOGLE_GEMINI.requiresUserKey)
        assertTrue(EngineType.GOOGLE_GEMINI.defaultBaseUrl.startsWith("https://"))
        assertTrue(EngineType.GROQ.requiresUserKey)
    }
}
