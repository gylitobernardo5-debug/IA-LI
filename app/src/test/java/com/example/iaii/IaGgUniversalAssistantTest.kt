package com.example.iaii

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.accessibility.ScreenVisionReader
import com.example.iaii.accessibility.VisionReadResult
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineType
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ActionValidationResult
import com.example.iaii.execution.ActionValidator
import com.example.iaii.execution.AssistantSnapshotUi
import com.example.iaii.execution.AssistantState
import com.example.iaii.execution.ChoiceOption
import com.example.iaii.execution.PendingChoice
import com.example.iaii.execution.PlannedAction
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.NavigationDecision
import com.example.iaii.navigation.ResolvedIntent
import com.example.iaii.navigation.ScreenStateAnalyzer
import com.example.iaii.navigation.SmartNavigator
import com.example.iaii.navigation.SmartWorkflows
import com.example.iaii.security.RiskCategory
import com.example.iaii.storage.PreferencesRepository
import com.example.iaii.ui.AssistantScreen
import com.example.ui.theme.IaIiTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IaGgUniversalAssistantTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun makeEl(
        id: Int,
        text: String = "",
        desc: String = "",
        role: String = "Botão",
        clickable: Boolean = true,
        editable: Boolean = false,
        listItem: Boolean = false,
        top: Int = 200,
        height: Int = 180
    ) = ScreenElement(
        id = id,
        text = text,
        contentDescription = desc,
        viewId = "",
        role = role,
        isClickable = clickable,
        isLongClickable = false,
        isEditable = editable,
        isScrollable = false,
        isCheckable = false,
        isChecked = false,
        isSelected = false,
        isEnabled = true,
        isPassword = false,
        isListItem = listItem,
        depth = 1,
        bounds = ScreenBounds(0, top, 1080, top + height)
    )

    private fun makeSnap(pkg: String, elements: List<ScreenElement>) = ScreenSnapshot(
        packageName = pkg,
        windowTitle = "",
        isDialog = false,
        elements = elements,
        tabs = emptyList(),
        canScrollUp = false,
        canScrollDown = true,
        canScrollLeft = false,
        canScrollRight = false,
        fingerprint = "fp_${pkg}_${elements.size}",
        capturedAtMs = 1L
    )

    @Test
    fun `play store distinguishes Free Fire MAX from Free Fire and ignores sponsored ads`() {
        val snap = makeSnap(
            SmartWorkflows.PLAY_STORE_PACKAGE,
            listOf(
                makeEl(1, text = "Patrocinado · Free Fire MAX Clone", top = 120),
                makeEl(2, text = "Free Fire MAX", top = 320),
                makeEl(3, text = "Free Fire: 7th Anniversary", top = 520),
                makeEl(4, text = "Outro jogo qualquer", top = 720)
            )
        )
        val matches = SmartWorkflows.findTopPlayStoreMatches(snap, "Free Fire MAX", maxCount = 4)
        assertEquals(1, matches.size)
        assertEquals("Free Fire MAX", matches.first().text)

        val broadMatches = SmartWorkflows.findTopPlayStoreMatches(snap, "Free Fire", maxCount = 4)
        assertEquals(2, broadMatches.size)
        assertTrue(broadMatches.any { it.text == "Free Fire MAX" })
        assertTrue(broadMatches.any { it.text.startsWith("Free Fire:") })
        assertFalse(broadMatches.any { it.text.startsWith("Patrocinado") })
    }

    @Test
    fun `unreadable screen message explicitly states inability to read and never claims nonexistence`() {
        val noOcr = SmartWorkflows.formatUnreadableScreenMessage("Play Store")
        assertTrue(noOcr.contains("Não consegui ler"))
        assertTrue(noOcr.contains("Não posso afirmar que o resultado não existe"))

        val withOcr = SmartWorkflows.formatUnreadableScreenMessage("YouTube", "Texto visível: Leviano Oficial")
        assertTrue(withOcr.contains("Não consegui ler"))
        assertTrue(withOcr.contains("Leviano Oficial"))
    }

    @Test
    fun `screen vision reader parses real Gemini and OpenAI JSON and stays honest when unconfigured`() = runBlocking {
        val unconfigured = ScreenVisionReader.readScreenshotWithEngine("abc", null, "")
        assertTrue(unconfigured is VisionReadResult.Unavailable)

        val geminiNoKey = EngineConfig(
            id = "gemini",
            displayName = "Google Gemini",
            type = EngineType.GOOGLE_GEMINI,
            baseUrl = EngineType.GOOGLE_GEMINI.defaultBaseUrl,
            selectedModel = "gemini-2.5-flash",
            enabled = true,
            priority = 1
        )
        val missingKeyRes = ScreenVisionReader.readScreenshotWithEngine("abc", geminiNoKey, "")
        assertTrue(missingKeyRes is VisionReadResult.Unavailable)

        val geminiJson = """
            {"candidates":[{"content":{"parts":[{"text":"Play Store aberta. Botão Instalar visível."}]}}]}
        """.trimIndent()
        assertEquals(
            "Play Store aberta. Botão Instalar visível.",
            ScreenVisionReader.parseGeminiVisionResponse(geminiJson)
        )

        val openAiJson = """
            {"choices":[{"message":{"content":"YouTube: 2 vídeos visíveis."}}]}
        """.trimIndent()
        assertEquals(
            "YouTube: 2 vídeos visíveis.",
            ScreenVisionReader.parseOpenAiVisionResponse(openAiJson)
        )
    }

    @Test
    fun `youtube search returns multiple ranked media results and distinguishes PendingChoice actionKind`() {
        val snap = makeSnap(
            SmartWorkflows.YOUTUBE_PACKAGE,
            listOf(
                makeEl(1, text = "Leviano", editable = true, top = 80, height = 96),
                makeEl(2, text = "Anúncio: Loja Online", top = 200),
                makeEl(3, text = "Leviano - Vídeo Oficial 3:45 120 mil visualizações", listItem = true, top = 360),
                makeEl(4, text = "Leviano Ao Vivo em Maputo 5:12 80 mil visualizações", listItem = true, top = 600)
            )
        )
        val results = ScreenStateAnalyzer.findMediaResults(snap, "Leviano", maxCount = 4)
        assertEquals(2, results.size)
        assertTrue(results[0].text.contains("Vídeo Oficial"))
        assertTrue(results[1].text.contains("Maputo"))

        val searchChoice = PendingChoice(
            contextLabel = "YouTube",
            appName = "YouTube",
            query = "Leviano",
            options = results.mapIndexed { i, e -> ChoiceOption(i + 1, e.text, 0, e.bounds.top, 1080, e.bounds.bottom) },
            actionKind = PendingChoice.ACTION_OPEN_SEARCH_RESULT
        )
        assertEquals(PendingChoice.ACTION_OPEN_SEARCH_RESULT, searchChoice.actionKind)
    }

    @Test
    fun `settings uninstall intent is parsed and always requires explicit confirmation`() {
        val intent1 = IntentUnderstanding.understand("GG, vai às definições e desinstala o WhatsApp.")
        assertTrue("Got $intent1", intent1 is ResolvedIntent.SettingsUninstallApp)
        assertEquals("WhatsApp", (intent1 as ResolvedIntent.SettingsUninstallApp).appName)

        val intent2 = IntentUnderstanding.understand("Desinstala TikTok.")
        assertTrue("Got $intent2", intent2 is ResolvedIntent.SettingsUninstallApp)
        assertEquals("TikTok", (intent2 as ResolvedIntent.SettingsUninstallApp).appName)

        val action = PlannedAction(ActionType.SETTINGS_UNINSTALL_APP, target = "WhatsApp")
        val validation = ActionValidator.validate(
            action = action,
            enforceConfirmation = false,
            autonomousMode = true
        )
        assertTrue("Expected NeedsConfirmation, got $validation", validation is ActionValidationResult.NeedsConfirmation)
        assertEquals(RiskCategory.DELETE, (validation as ActionValidationResult.NeedsConfirmation).category)
    }

    @Test
    fun `navigator does not scroll when requested target is already visible`() {
        val snap = makeSnap(
            SmartWorkflows.PLAY_STORE_PACKAGE,
            listOf(
                makeEl(1, text = "Free Fire MAX", top = 260),
                makeEl(2, text = "Instalar", top = 480)
            )
        )
        val navigator = SmartNavigator(maxSteps = 5)
        val decision = navigator.decideNext(snap, "Instalar")
        assertTrue("Expected Found, got $decision", decision is NavigationDecision.Found)
    }

    @Test
    fun `assistant state labels match clear Portuguese states and OCR and TTS fallback toggles persist`() {
        assertEquals("A ouvir", AssistantState.LISTENING.labelPt)
        assertEquals("A observar", AssistantState.CHECKING.labelPt)
        assertEquals("A aguardar confirmação", AssistantState.AWAITING_AUTHORIZATION.labelPt)
        assertEquals("Pausado", AssistantState.PAUSED.labelPt)
        assertEquals("Concluído", AssistantState.COMPLETED.labelPt)

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repo = PreferencesRepository(ctx)
        assertFalse(repo.settings.value.allowScreenCaptureOcr)
        assertFalse(repo.settings.value.allowAndroidTtsFallback)

        repo.update { it.copy(allowScreenCaptureOcr = true, allowAndroidTtsFallback = true) }
        val reloaded = PreferencesRepository(ctx)
        assertTrue(reloaded.settings.value.allowScreenCaptureOcr)
        assertTrue(reloaded.settings.value.allowAndroidTtsFallback)
    }

    @Test
    fun `assistant three-dots menu opens and triggers real navigation and read screen actions`() {
        var readCalled = false
        var settingsOpened = false
        var promptOpened = false
        composeRule.setContent {
            IaIiTheme {
                AssistantScreen(
                    uiState = AssistantSnapshotUi(state = AssistantState.READY, statusMessage = "Pronto"),
                    accessibilityConnected = true,
                    hasRealEngineConfigured = true,
                    autonomousMode = true,
                    commandLogs = emptyList(),
                    onStartOrCancelVoice = {},
                    onFinishVoiceManually = {},
                    onRepeatLastCommand = {},
                    onAutonomousModeChanged = {},
                    onSubmitTextCommand = {},
                    onEmergencyStop = {},
                    onReadScreenNow = {
                        readCalled = true
                        "Ecrã lido com sucesso."
                    },
                    onClearHistory = {},
                    onOpenEngines = {},
                    onOpenSettings = { settingsOpened = true },
                    onOpenPrompt = { promptOpened = true }
                )
            }
        }

        composeRule.onNodeWithTag("assistant_more_menu_button").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("menu_read_screen").assertIsDisplayed().performClick()
        assertTrue(readCalled)

        composeRule.onNodeWithTag("assistant_more_menu_button").performClick()
        composeRule.onNodeWithTag("menu_open_prompt").assertIsDisplayed().performClick()
        assertTrue(promptOpened)

        composeRule.onNodeWithTag("assistant_more_menu_button").performClick()
        composeRule.onNodeWithTag("menu_open_settings").assertIsDisplayed().performClick()
        assertTrue(settingsOpened)
    }
}
