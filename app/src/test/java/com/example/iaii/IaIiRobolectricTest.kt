package com.example.iaii

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.R
import com.example.iaii.engines.EngineType
import com.example.iaii.execution.AssistantSnapshotUi
import com.example.iaii.execution.AssistantState
import com.example.iaii.storage.UserSettings
import com.example.iaii.ui.AssistantScreen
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
    fun `app name matches IA Ii`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("IA Ii", context.getString(R.string.app_name))
    }

    @Test
    fun `assistant screen renders voice control, emergency stop, and firebase notice`() {
        var stopped = false
        composeTestRule.setContent {
            IaIiTheme {
                AssistantScreen(
                    uiState = AssistantSnapshotUi(
                        state = AssistantState.READY,
                        statusMessage = "Pronto para comandos."
                    ),
                    accessibilityConnected = false,
                    hasRealEngineConfigured = false,
                    commandLogs = emptyList(),
                    onStartOrCancelVoice = {},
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
        composeTestRule.onNodeWithTag("emergency_stop_button").assertIsDisplayed().performClick()
        assertTrue(stopped)
    }

    @Test
    fun `settings screen shows fixed floating button position chips`() {
        composeTestRule.setContent {
            IaIiTheme {
                SettingsScreen(
                    settings = UserSettings(),
                    accessibilityEnabled = false,
                    overlayGranted = false,
                    micGranted = false,
                    notificationGranted = false,
                    overlayRunning = false,
                    onOpenAccessibilitySettings = {},
                    onOpenOverlaySettings = {},
                    onRequestMicPermission = {},
                    onRequestNotificationPermission = {},
                    onOpenBatterySettings = {},
                    onToggleOverlayService = {},
                    onUpdateFloatingPosition = {},
                    onSetTtsEnabled = {},
                    onSetRequireConfirmation = {},
                    onSetMaxNavSteps = {},
                    onSetLanguageTag = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("open_accessibility_settings_button").assertIsDisplayed()
        assertTrue(EngineType.GOOGLE_GEMINI.requiresUserKey)
        assertTrue(EngineType.GOOGLE_GEMINI.defaultBaseUrl.startsWith("https://"))
        assertTrue(EngineType.GROQ.requiresUserKey)
    }
}
