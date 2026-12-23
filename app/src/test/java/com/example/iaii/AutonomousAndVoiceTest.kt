package com.example.iaii

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.execution.ActionPlanParser
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ActionValidationResult
import com.example.iaii.execution.ActionValidator
import com.example.iaii.execution.PlanParseResult
import com.example.iaii.execution.PlannedAction
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.ResolvedIntent
import com.example.iaii.navigation.SmartWorkflows
import com.example.iaii.engines.ModelCapabilityCategory
import com.example.iaii.engines.classifyModelCategory
import com.example.iaii.storage.PreferencesRepository
import com.example.iaii.voice.VoiceApiTester
import com.example.iaii.voice.VoiceProviderPreset
import com.example.iaii.voice.VoiceRecognizerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutonomousAndVoiceTest {

    @Test
    fun `intent understanding parses Play Store install command completely`() {
        val intent = IntentUnderstanding.understand("Vai à Play Store, procura Mini Militia, baixa e instala.")
        assertTrue("Expected PlayStoreInstall but got $intent", intent is ResolvedIntent.PlayStoreInstall)
        assertEquals("Mini Militia", (intent as ResolvedIntent.PlayStoreInstall).appName)

        val plan = IntentUnderstanding.toActionPlan(intent)
        assertEquals(ActionType.PLAYSTORE_INSTALL, plan?.actions?.single()?.action)
        assertEquals("Mini Militia", plan?.actions?.single()?.target)
    }

    @Test
    fun `intent understanding parses YouTube search phrasing variations`() {
        val direct = IntentUnderstanding.understand("Vai ao YouTube e pesquisa Leviano.")
        assertTrue("Expected SearchInApp but got $direct", direct is ResolvedIntent.SearchInApp)
        assertEquals("YouTube", (direct as ResolvedIntent.SearchInApp).appName)
        assertEquals("Leviano", direct.query)

        val reversed = IntentUnderstanding.understand("Procura música Leviano no YouTube")
        assertTrue("Expected SearchInApp but got $reversed", reversed is ResolvedIntent.SearchInApp)
        assertEquals("YouTube", (reversed as ResolvedIntent.SearchInApp).appName)
        assertEquals("Leviano", reversed.query)

        val whatsapp = IntentUnderstanding.understand("Abre o WhatsApp e procura a conversa do João")
        assertTrue("Expected SearchInApp but got $whatsapp", whatsapp is ResolvedIntent.SearchInApp)
        assertEquals("WhatsApp", (whatsapp as ResolvedIntent.SearchInApp).appName)
        assertEquals("João", whatsapp.query)
    }

    @Test
    fun `intent understanding handles consecutive stop listening and emergency stop`() {
        assertEquals(ResolvedIntent.StopListening, IntentUnderstanding.understand("desliga o microfone"))
        assertEquals(ResolvedIntent.StopListening, IntentUnderstanding.understand("por favor para de ouvir"))
        assertEquals(ResolvedIntent.EmergencyStop, IntentUnderstanding.understand("PARAR"))
        assertEquals(ResolvedIntent.EmergencyStop, IntentUnderstanding.understand("para tudo"))
    }

    @Test
    fun `action plan parser handles goal_completed and search_in_app with backward compatibility`() {
        val incompleteJson = """
            {
              "reply": "A abrir YouTube para pesquisar.",
              "needs_clarification": false,
              "goal_completed": false,
              "actions": [
                {"action": "search_in_app", "target": "YouTube", "text": "Leviano"}
              ]
            }
        """.trimIndent()
        val parsedResult = ActionPlanParser.parse(incompleteJson)
        assertTrue(parsedResult is PlanParseResult.Valid)
        val parsed = (parsedResult as PlanParseResult.Valid).plan
        assertFalse(parsed.goalCompleted)
        assertEquals(ActionType.SEARCH_IN_APP, parsed.actions.single().action)
        assertEquals("YouTube", parsed.actions.single().target)
        assertEquals("Leviano", parsed.actions.single().text)

        val legacyJson = """
            {
              "reply": "Pronto.",
              "needs_clarification": false,
              "actions": [{"action": "home"}]
            }
        """.trimIndent()
        val legacyResult = ActionPlanParser.parse(legacyJson)
        assertTrue(legacyResult is PlanParseResult.Valid)
        assertTrue((legacyResult as PlanParseResult.Valid).plan.goalCompleted)
    }

    @Test
    fun `action validator checks search_in_app target and query`() {
        val missingText = ActionValidator.validate(PlannedAction(ActionType.SEARCH_IN_APP, target = "YouTube", text = ""))
        assertTrue(missingText is ActionValidationResult.Rejected)

        val missingTarget = ActionValidator.validate(PlannedAction(ActionType.SEARCH_IN_APP, target = "", text = "Leviano"))
        assertTrue(missingTarget is ActionValidationResult.Rejected)

        val valid = ActionValidator.validate(PlannedAction(ActionType.SEARCH_IN_APP, target = "YouTube", text = "Leviano"))
        assertTrue(valid is ActionValidationResult.Approved)
    }

    @Test
    fun `play store status detects in progress and installed accurately`() {
        val downloading = snapshotOf(
            packageName = "com.android.vending",
            element(id = 1, text = "A transferir..."),
            element(id = 2, text = "Cancelar")
        )
        assertEquals(SmartWorkflows.InstallStatus.IN_PROGRESS, SmartWorkflows.detectPlayStoreInstallStatus(downloading))

        val pending = snapshotOf(
            packageName = "com.android.vending",
            element(id = 1, text = "Pendente")
        )
        assertEquals(SmartWorkflows.InstallStatus.IN_PROGRESS, SmartWorkflows.detectPlayStoreInstallStatus(pending))

        val installed = snapshotOf(
            packageName = "com.android.vending",
            element(id = 1, text = "Desinstalar"),
            element(id = 2, text = "Abrir")
        )
        assertEquals(SmartWorkflows.InstallStatus.INSTALLED, SmartWorkflows.detectPlayStoreInstallStatus(installed))
    }

    @Test
    fun `voice api tester parses real ElevenLabs voices, OpenAI presets, and keeps Groq empty`() {
        val elevenJson = """
            {
              "voices": [
                {"voice_id": "v_abc", "name": "Raquel", "labels": {"accent": "portuguese", "gender": "female"}},
                {"voice_id": "v_def", "name": "Tiago", "labels": {"accent": "mozambican", "gender": "male"}}
              ]
            }
        """.trimIndent()
        val elevenVoices = VoiceApiTester.parseVoices(VoiceProviderPreset.ELEVENLABS, elevenJson)
        assertEquals(2, elevenVoices.size)
        assertEquals("v_abc", elevenVoices[0].id)
        assertEquals("Raquel", elevenVoices[0].name)
        assertTrue(elevenVoices[0].detail.contains("portuguese"))

        val openAiVoices = VoiceApiTester.parseVoices(VoiceProviderPreset.OPENAI, """{"data":[]}""")
        assertEquals(VoiceApiTester.openAiStandardVoices.size, openAiVoices.size)

        val groqVoices = VoiceApiTester.parseVoices(VoiceProviderPreset.GROQ, """{"data":[{"id":"whisper-large-v3"}]}""")
        assertTrue(groqVoices.isEmpty())
    }

    @Test
    fun `screen element recognizes YouTube menu_item_1 search icon`() {
        val searchIcon = element(
            id = 10,
            text = "",
            contentDescription = "",
            viewId = "com.google.android.youtube:id/menu_item_1",
            clickable = true
        )
        assertTrue(searchIcon.isSearchControl)
    }

    @Test
    fun `preferences repository persists continuous voice mode and selected voice id`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = PreferencesRepository(context)
        repo.update {
            it.copy(
                continuousVoiceMode = false,
                voiceEngineVoiceId = "nova"
            )
        }
        val reloaded = PreferencesRepository(context)
        assertFalse(reloaded.settings.value.continuousVoiceMode)
        assertEquals("nova", reloaded.settings.value.voiceEngineVoiceId)

        repo.update {
            it.copy(
                continuousVoiceMode = true,
                voiceEngineVoiceId = "v_real_123"
            )
        }
        val reloadedAgain = PreferencesRepository(context)
        assertTrue(reloadedAgain.settings.value.continuousVoiceMode)
        assertEquals("v_real_123", reloadedAgain.settings.value.voiceEngineVoiceId)
    }

    @Test
    fun `model classifier separates intelligence, STT, TTS and other accurately`() {
        assertEquals(ModelCapabilityCategory.INTELLIGENCE, classifyModelCategory("llama-3.3-70b-versatile", true))
        assertEquals(ModelCapabilityCategory.INTELLIGENCE, classifyModelCategory("gemini-2.5-flash", true))
        assertEquals(ModelCapabilityCategory.SPEECH_TO_TEXT, classifyModelCategory("whisper-large-v3-turbo", true))
        assertEquals(ModelCapabilityCategory.SPEECH_TO_TEXT, classifyModelCategory("distil-whisper-large-v3-en", true))
        assertEquals(ModelCapabilityCategory.TEXT_TO_SPEECH, classifyModelCategory("tts-1-hd", true))
        assertEquals(ModelCapabilityCategory.TEXT_TO_SPEECH, classifyModelCategory("playai-tts", true))
        assertEquals(ModelCapabilityCategory.TEXT_TO_SPEECH, classifyModelCategory("eleven_multilingual_v2", true))
        assertEquals(ModelCapabilityCategory.OTHER, classifyModelCategory("text-embedding-3-small", false))
        assertEquals(ModelCapabilityCategory.OTHER, classifyModelCategory("dall-e-3", true))
    }

    @Test
    fun `play store matcher skips sponsored ads, refuses unrelated apps, and picks requested app`() {
        val snap = snapshotOf(
            packageName = "com.android.vending",
            element(id = 1, text = "Patrocinado · Mini Militia Clone"),
            element(id = 2, text = "Free Shooter Battle"),
            element(id = 3, text = "Mini Militia - War.io")
        )
        val match = SmartWorkflows.findBestPlayStoreMatch(snap, "Mini Militia")
        assertEquals("Mini Militia - War.io", match?.text)

        val unrelated = snapshotOf(
            packageName = "com.android.vending",
            element(id = 1, text = "Free Shooter Battle"),
            element(id = 2, text = "Call of Action")
        )
        assertNull(SmartWorkflows.findBestPlayStoreMatch(unrelated, "Mini Militia"))
    }

    @Test
    fun `play store extracts download percentage and detects user intervention dialogs`() {
        val progressSnap = snapshotOf(
            packageName = "com.android.vending",
            element(id = 1, text = "A transferir... 47%"),
            element(id = 2, text = "Cancelar")
        )
        assertEquals("47%", SmartWorkflows.extractDownloadProgress(progressSnap))

        val dialogSnap = ScreenSnapshot(
            packageName = "com.android.vending",
            windowTitle = "Play Store",
            isDialog = true,
            elements = listOf(element(id = 1, text = "Iniciar sessão para transferir")),
            tabs = emptyList(),
            canScrollUp = false,
            canScrollDown = false,
            canScrollLeft = false,
            canScrollRight = false,
            fingerprint = "fp_dialog",
            capturedAtMs = 1L
        )
        assertTrue(SmartWorkflows.hasPlayStoreUserInterventionDialog(dialogSnap))
    }

    @Test
    fun `voice echo guard filters own TTS reply without blocking stop or new commands`() {
        val lastReplyNorm = VoiceRecognizerManager.normalizeForEcho(
            "Pesquisa por Leviano apresentada em YouTube. Estou pronto para o próximo comando."
        )
        val now = 20_000L
        assertTrue(
            VoiceRecognizerManager.isLikelyEchoOfReply(
                transcript = "Estou pronto para o próximo comando",
                lastReplyNormalized = lastReplyNorm,
                lastReplyAtMs = now - 2_000L,
                nowMs = now
            )
        )
        assertFalse(
            VoiceRecognizerManager.isLikelyEchoOfReply(
                transcript = "PARAR",
                lastReplyNormalized = lastReplyNorm,
                lastReplyAtMs = now - 1_000L,
                nowMs = now
            )
        )
        assertFalse(
            VoiceRecognizerManager.isLikelyEchoOfReply(
                transcript = "Vai à Play Store procura Mini Militia e baixa",
                lastReplyNormalized = lastReplyNorm,
                lastReplyAtMs = now - 1_000L,
                nowMs = now
            )
        )
    }

    @Test
    fun `intent understanding supports download synonyms without requiring install word`() {
        val a = IntentUnderstanding.understand("Vai à Play Store, procura Mini Militia e baixa.")
        assertTrue("Expected PlayStoreInstall but got $a", a is ResolvedIntent.PlayStoreInstall)
        assertEquals("Mini Militia", (a as ResolvedIntent.PlayStoreInstall).appName)

        val b = IntentUnderstanding.understand("Descarrega Mini Militia na Google Play")
        assertTrue("Expected PlayStoreInstall but got $b", b is ResolvedIntent.PlayStoreInstall)
        assertEquals("Mini Militia", (b as ResolvedIntent.PlayStoreInstall).appName)
    }

    private fun element(
        id: Int,
        text: String,
        contentDescription: String = "",
        viewId: String = "",
        clickable: Boolean = true
    ) = ScreenElement(
        id = id,
        text = text,
        contentDescription = contentDescription,
        viewId = viewId,
        role = if (clickable) "Botão" else "Texto",
        isClickable = clickable,
        isLongClickable = false,
        isEditable = false,
        isScrollable = false,
        isCheckable = false,
        isChecked = false,
        isSelected = false,
        isEnabled = true,
        isPassword = false,
        isListItem = false,
        depth = 1,
        bounds = ScreenBounds(0, 0, 100, 100)
    )

    private fun snapshotOf(packageName: String, vararg elements: ScreenElement) = ScreenSnapshot(
        packageName = packageName,
        windowTitle = "",
        isDialog = false,
        elements = elements.toList(),
        tabs = emptyList(),
        canScrollUp = false,
        canScrollDown = false,
        canScrollLeft = false,
        canScrollRight = false,
        fingerprint = "fp_$packageName",
        capturedAtMs = 1L
    )
}
