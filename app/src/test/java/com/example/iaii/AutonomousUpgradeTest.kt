package com.example.iaii

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ActionValidationResult
import com.example.iaii.execution.ActionValidator
import com.example.iaii.execution.PlannedAction
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.ResolvedIntent
import com.example.iaii.navigation.ScreenPhase
import com.example.iaii.navigation.ScreenStateAnalyzer
import com.example.iaii.navigation.SmartWorkflows
import com.example.iaii.storage.UserSettings
import com.example.iaii.ui.SettingsScreen
import com.example.iaii.voice.VoiceApiTester
import com.example.iaii.voice.VoiceProviderPreset
import com.example.ui.theme.IaIiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutonomousUpgradeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun element(
        id: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        role: String = "Botão",
        clickable: Boolean = true,
        editable: Boolean = false,
        selected: Boolean = false,
        listItem: Boolean = false,
        top: Int = 200,
        bottom: Int = 340
    ) = ScreenElement(
        id = id,
        text = text,
        contentDescription = desc,
        viewId = viewId,
        role = role,
        isClickable = clickable,
        isLongClickable = false,
        isEditable = editable,
        isScrollable = false,
        isCheckable = false,
        isChecked = false,
        isSelected = selected,
        isEnabled = true,
        isPassword = false,
        isListItem = listItem,
        depth = 1,
        bounds = ScreenBounds(0, top, 1080, bottom)
    )

    private fun snapshot(
        pkg: String,
        elements: List<ScreenElement>,
        isDialog: Boolean = false
    ) = ScreenSnapshot(
        packageName = pkg,
        windowTitle = "",
        isDialog = isDialog,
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
    fun `pcm16ToWavBytes generates valid 44-byte RIFF WAVE header`() {
        val pcm = ByteArray(480) { (it % 127).toByte() }
        val wav = VoiceApiTester.pcm16ToWavBytes(pcm, sampleRate = 24000, channels = 1)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals("fmt ", String(wav, 12, 4))
        assertEquals("data", String(wav, 36, 4))
    }

    @Test
    fun `parseGeminiModelsPage classifies text and audio tts models with pagination token`() {
        val json = """
            {
              "models": [
                {
                  "name": "models/gemini-2.5-flash-preview-tts",
                  "displayName": "Gemini 2.5 Flash TTS",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash",
                  "displayName": "Gemini 2.5 Flash",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/text-embedding-004",
                  "displayName": "Embedding",
                  "supportedGenerationMethods": ["embedContent"]
                }
              ],
              "nextPageToken": "PAGE_2_TOKEN"
            }
        """.trimIndent()
        val (models, nextToken) = VoiceApiTester.parseGeminiModelsPage(json)
        assertEquals("PAGE_2_TOKEN", nextToken)
        assertEquals(2, models.size)
        val tts = models.first { it.id == "gemini-2.5-flash-preview-tts" }
        assertTrue(tts.supportsAudioTts)
        assertFalse(tts.supportsText)
        val flash = models.first { it.id == "gemini-2.5-flash" }
        assertTrue(flash.supportsText)
        assertFalse(flash.supportsAudioTts)
        assertTrue(VoiceApiTester.parseVoices(VoiceProviderPreset.GEMINI, "{}").any { it.id == "Kore" })
    }

    @Test
    fun `extractGeminiInlineAudio decodes base64 pcm and sample rate`() {
        // Base64 de 4 bytes [0x01, 0x02, 0x03, 0x04] = "AQIDBA=="
        val json = """
            {
              "candidates": [{
                "content": {
                  "parts": [{
                    "inlineData": {
                      "mimeType": "audio/L16;codec=pcm;rate=24000",
                      "data": "AQIDBA=="
                    }
                  }]
                }
              }]
            }
        """.trimIndent()
        val parsed = VoiceApiTester.extractGeminiInlineAudio(json)
        assertNotNull(parsed)
        assertEquals(24000, parsed!!.second)
        assertEquals(4, parsed.first.size)
        assertEquals(1.toByte(), parsed.first[0])
        assertEquals(4.toByte(), parsed.first[3])
    }

    @Test
    fun `intent understanding parses youtube open first result, converse with gemini, and play store`() {
        val yt = IntentUnderstanding.understand("Vai ao YouTube, pesquisa Leviano e clica no primeiro resultado.")
        assertTrue("Got $yt", yt is ResolvedIntent.SearchInApp)
        yt as ResolvedIntent.SearchInApp
        assertEquals("YouTube", yt.appName)
        assertTrue("Query should contain Leviano: ${yt.query}", yt.query.contains("Leviano", ignoreCase = true))
        assertTrue(yt.openFirstResult)
        val ytPlan = IntentUnderstanding.toActionPlan(yt)
        assertEquals("open_first", ytPlan?.actions?.single()?.direction)

        val converse = IntentUnderstanding.understand("Abre o Gemini e conversa com ele.")
        assertTrue("Got $converse", converse is ResolvedIntent.ConverseWithAiApp)
        converse as ResolvedIntent.ConverseWithAiApp
        assertEquals("Gemini", converse.appName)
        assertEquals(
            ActionValidationResult.Approved,
            ActionValidator.validate(PlannedAction(ActionType.CONVERSE_WITH_APP, target = "Gemini"))
        )
        assertTrue(
            ActionValidator.validate(PlannedAction(ActionType.CONVERSE_WITH_APP, target = "")) is ActionValidationResult.Rejected
        )

        val ps = IntentUnderstanding.understand("Vai à Play Store e baixa Mini Militia.")
        assertTrue("Got $ps", ps is ResolvedIntent.PlayStoreInstall)
        assertEquals("Mini Militia", (ps as ResolvedIntent.PlayStoreInstall).appName)
    }

    @Test
    fun `play store match accepts clear variation and skips sponsored ads and unrelated apps`() {
        val snap = snapshot(
            pkg = "com.android.vending",
            elements = listOf(
                element(1, text = "Patrocinado · Mini Militia Clone Ads", top = 220, bottom = 340),
                element(2, text = "Outro Jogo de Futebol", top = 360, bottom = 480),
                element(3, text = "Mini Militia Classic", top = 500, bottom = 620)
            )
        )
        val match = SmartWorkflows.findBestPlayStoreMatch(snap, "Mini Militia")
        assertNotNull(match)
        assertEquals("Mini Militia Classic", match?.text)
    }

    @Test
    fun `screen state analyzer detects loading, search ready, results ready, completed, and blocked`() {
        assertEquals(ScreenPhase.APP_OPENING, ScreenStateAnalyzer.analyze(null, "com.android.vending"))
        assertEquals(
            ScreenPhase.LOADING,
            ScreenStateAnalyzer.analyze(
                snapshot("com.google.android.youtube", listOf(element(1, role = "ProgressBar", text = "A carregar..."))),
                "youtube"
            )
        )
        assertEquals(
            ScreenPhase.SEARCH_READY,
            ScreenStateAnalyzer.analyze(
                snapshot("com.google.android.youtube", listOf(element(1, text = "", editable = true, role = "Campo"))),
                "youtube"
            )
        )
        assertEquals(
            ScreenPhase.RESULTS_READY,
            ScreenStateAnalyzer.analyze(
                snapshot(
                    "com.google.android.youtube",
                    listOf(
                        element(1, text = "Leviano", editable = true, top = 80, bottom = 150),
                        element(2, desc = "Leviano - Vídeo Oficial 3:45 · 120 mil visualizações", listItem = true, top = 320, bottom = 700)
                    )
                ),
                "youtube",
                lastQuery = "Leviano"
            )
        )
        assertEquals(
            ScreenPhase.ACTION_COMPLETED,
            ScreenStateAnalyzer.analyze(
                snapshot(
                    "com.android.vending",
                    listOf(element(1, text = "Desinstalar"), element(2, text = "Abrir"))
                ),
                "com.android.vending"
            )
        )
        assertEquals(
            ScreenPhase.BLOCKED_OR_ERROR,
            ScreenStateAnalyzer.analyze(
                snapshot("com.android.vending", listOf(element(1, text = "Iniciar sessão para continuar")), isDialog = true),
                "com.android.vending"
            )
        )
    }

    @Test
    fun `assessGameOrCustomAppControl flags opaque game canvas honestly`() {
        val subwaySnap = snapshot(
            pkg = "com.kiloo.subwaysurf",
            elements = listOf(element(1, role = "SurfaceView", viewId = "unitySurfaceView", clickable = false))
        )
        val assessment = ScreenStateAnalyzer.assessGameOrCustomAppControl(subwaySnap)
        assertTrue(assessment.isOpaqueCanvasLikely)
        assertTrue(assessment.reason.contains("canvas", ignoreCase = true))

        val ytSnap = snapshot(
            pkg = "com.google.android.youtube",
            elements = listOf(
                element(1, text = "Início"),
                element(2, text = "Shorts"),
                element(3, text = "Subscrições"),
                element(4, text = "Leviano - Clipe Oficial")
            )
        )
        assertFalse(ScreenStateAnalyzer.assessGameOrCustomAppControl(ytSnap).isOpaqueCanvasLikely)
    }

    @Test
    fun `findFirstMediaResult skips chips, search bar, and ads to pick first real video`() {
        val snap = snapshot(
            pkg = "com.google.android.youtube",
            elements = listOf(
                element(1, text = "Leviano", editable = true, top = 60, bottom = 140),
                element(2, text = "Tudo", selected = true, top = 160, bottom = 230),
                element(3, text = "Shorts", top = 160, bottom = 230),
                element(4, text = "Patrocinado · Loja Online Leviano", listItem = true, top = 260, bottom = 520),
                element(5, desc = "Leviano - Música Oficial · 4:12 · 500 mil visualizações", listItem = true, top = 540, bottom = 920),
                element(6, text = "Início", top = 1920, bottom = 2040)
            )
        )
        val result = ScreenStateAnalyzer.findFirstMediaResult(snap, "Leviano")
        assertNotNull(result)
        assertEquals(5, result?.id)

        val emptySnap = snapshot("com.google.android.youtube", listOf(element(1, text = "Tudo", top = 160, bottom = 230)))
        assertNull(ScreenStateAnalyzer.findFirstMediaResult(emptySnap, "Leviano"))
    }

    @Test
    fun `settings screen shows gemini provider and test all models button`() {
        composeTestRule.setContent {
            IaIiTheme {
                SettingsScreen(
                    settings = UserSettings(voiceEngineProvider = VoiceProviderPreset.GEMINI.id),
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
        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("voice_provider_gemini"))
        composeTestRule.onNodeWithTag("voice_provider_gemini").assertIsDisplayed()
        composeTestRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("voice_engine_test_all_button"))
        composeTestRule.onNodeWithTag("voice_engine_test_all_button").assertIsDisplayed()
    }
}
