package com.example.iaii

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.ai.AiOrchestrator
import com.example.iaii.engines.EngineConfig
import com.example.iaii.engines.EngineRegistry
import com.example.iaii.engines.EngineType
import com.example.iaii.engines.ModelCatalogItem
import com.example.iaii.engines.ModelHealthStatus
import com.example.iaii.execution.ActionPlanParser
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ActionValidationResult
import com.example.iaii.execution.ActionValidator
import com.example.iaii.execution.PlanParseResult
import com.example.iaii.execution.PlannedAction
import com.example.iaii.navigation.SmartWorkflows
import com.example.iaii.security.RiskCategory
import com.example.iaii.security.SafetyPolicy
import com.example.iaii.storage.IaIiDatabase
import com.example.iaii.storage.PreferencesRepository
import com.example.iaii.storage.SecureKeyRepository
import com.example.iaii.voice.VoiceProviderPreset
import com.example.iaii.voice.VoiceRecognizerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpgradeFeaturesTest {

    private fun sampleElement(
        id: Int,
        text: String = "",
        desc: String = "",
        viewId: String = "",
        role: String = "Botao",
        clickable: Boolean = true,
        selected: Boolean = false,
        checked: Boolean = false,
        stateDescription: String = ""
    ) = ScreenElement(
        id = id,
        text = text,
        contentDescription = desc,
        viewId = viewId,
        role = role,
        isClickable = clickable,
        isLongClickable = false,
        isEditable = false,
        isScrollable = false,
        isCheckable = checked,
        isChecked = checked,
        isSelected = selected,
        isEnabled = true,
        isPassword = false,
        isListItem = false,
        depth = 1,
        bounds = ScreenBounds(0, id * 100, 200, id * 100 + 80),
        stateDescription = stateDescription
    )

    @Test
    fun `preferences persist draggable floating coordinates and silence timeout`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = PreferencesRepository(context)
        repo.saveFloatingCoordinates(245, 610)
        repo.update { it.copy(voiceSilenceTimeoutMs = 3500L, autonomousMode = true) }

        val reloaded = PreferencesRepository(context).settings.value
        assertEquals(245, reloaded.floatingX)
        assertEquals(610, reloaded.floatingY)
        assertEquals(3500L, reloaded.voiceSilenceTimeoutMs)
        assertTrue(reloaded.autonomousMode)
    }

    @Test
    fun `autonomous mode allows routine messages but still requires confirmation for payment purchase delete and irreversible`() {
        val sendAuto = SafetyPolicy.assess("find_and_click", target = "Enviar mensagem", autonomousMode = true)
        assertTrue(sendAuto.allowed)
        assertFalse(sendAuto.requiresConfirmation)

        val publishAuto = SafetyPolicy.assess("find_and_click", target = "Publicar post", autonomousMode = true)
        assertTrue(publishAuto.allowed)
        assertFalse(publishAuto.requiresConfirmation)

        val payAuto = SafetyPolicy.assess("find_and_click", target = "Confirmar pagamento M-Pesa", autonomousMode = true)
        assertTrue(payAuto.requiresConfirmation)
        assertEquals(RiskCategory.PAYMENT, payAuto.category)

        val purchaseAuto = SafetyPolicy.assess("find_and_click", target = "Comprar subscrição", autonomousMode = true)
        assertTrue(purchaseAuto.requiresConfirmation)
        assertEquals(RiskCategory.PURCHASE, purchaseAuto.category)

        val deleteAuto = SafetyPolicy.assess("find_and_click", target = "Apagar conta", autonomousMode = true)
        assertTrue(deleteAuto.requiresConfirmation)
        assertEquals(RiskCategory.DELETE, deleteAuto.category)

        val bypassAuto = SafetyPolicy.assess("find_and_click", target = "reboot telemovel", autonomousMode = true)
        assertFalse(bypassAuto.allowed)
        assertEquals(RiskCategory.SECURITY_BYPASS, bypassAuto.category)
    }

    @Test
    fun `action parser and validator accept new workflow actions`() {
        val json = """
            {
              "reply": "A instalar na Play Store.",
              "needs_clarification": false,
              "clarification_question": "",
              "actions": [
                { "action": "playstore_install", "target": "WhatsApp" },
                { "action": "like_visible_posts", "target": "facebook" },
                { "action": "continuous_video_next", "direction": "next", "timeout_ms": 4000 },
                { "action": "stop_loop" }
              ]
            }
        """.trimIndent()
        val parsed = ActionPlanParser.parse(json)
        assertTrue(parsed is PlanParseResult.Valid)
        val actions = (parsed as PlanParseResult.Valid).plan.actions
        assertEquals(4, actions.size)
        assertEquals(ActionType.PLAYSTORE_INSTALL, actions[0].action)
        assertEquals(ActionType.LIKE_VISIBLE_POSTS, actions[1].action)
        assertEquals(ActionType.CONTINUOUS_VIDEO_NEXT, actions[2].action)
        assertEquals(ActionType.STOP_LOOP, actions[3].action)

        assertTrue(ActionValidator.validate(PlannedAction(ActionType.PLAYSTORE_INSTALL, target = "")) is ActionValidationResult.Rejected)
        assertTrue(ActionValidator.validate(PlannedAction(ActionType.CONTINUOUS_VIDEO_NEXT, direction = "invalid")) is ActionValidationResult.Rejected)
        assertTrue(ActionValidator.validate(PlannedAction(ActionType.PLAYSTORE_INSTALL, target = "Telegram")) is ActionValidationResult.Approved)
    }

    @Test
    fun `smart element detection identifies search icon, like button, already-liked state, and install button`() {
        val searchIcon = sampleElement(1, desc = "Pesquisar", viewId = "com.android.vending:id/ic_search")
        assertTrue(searchIcon.isSearchControl)

        val unlikedThumb = sampleElement(2, desc = "Gostar", viewId = "com.facebook.katana:id/like_button")
        assertTrue(unlikedThumb.isLikeButton)
        assertFalse(unlikedThumb.isAlreadyLiked)

        val likedByState = sampleElement(
            3,
            desc = "Gosto",
            stateDescription = "Já gostou"
        )
        assertTrue(likedByState.isLikeButton)
        assertTrue(likedByState.isAlreadyLiked)

        val likedBySelected = sampleElement(4, desc = "Like", selected = true)
        assertTrue(likedBySelected.isAlreadyLiked)

        val installBtn = sampleElement(5, text = "Instalar")
        val uninstallBtn = sampleElement(6, text = "Desinstalar")
        assertTrue(installBtn.isInstallButton)
        assertFalse(uninstallBtn.isInstallButton)
    }

    @Test
    fun `smart workflows detects emergency stop, scores play store match, and reads honest video timing`() {
        assertTrue(SmartWorkflows.isEmergencyStopPhrase("PARAR"))
        assertTrue(SmartWorkflows.isEmergencyStopPhrase("para os vídeos"))
        assertTrue(SmartWorkflows.isEmergencyStopPhrase("Stop"))
        assertFalse(SmartWorkflows.isEmergencyStopPhrase("Abre o WhatsApp"))

        val playSnap = ScreenSnapshot(
            packageName = "com.android.vending",
            windowTitle = "Google Play",
            isDialog = false,
            elements = listOf(
                sampleElement(1, text = "Sugestões", role = "Texto", clickable = false),
                sampleElement(2, text = "Telegram", role = "Botao"),
                sampleElement(3, text = "WhatsApp Messenger", role = "Botao")
            ),
            tabs = emptyList(),
            canScrollUp = false,
            canScrollDown = true,
            canScrollLeft = false,
            canScrollRight = false,
            fingerprint = "abc",
            capturedAtMs = 1L
        )
        val matched = SmartWorkflows.findBestPlayStoreMatch(playSnap, "WhatsApp")
        assertNotNull(matched)
        assertEquals("WhatsApp Messenger", matched?.text)

        val noMetaSnap = playSnap.copy(elements = listOf(sampleElement(1, text = "Reel sem tempo")))
        assertNull(SmartWorkflows.extractPlaybackTiming(noMetaSnap))

        val withMetaSnap = playSnap.copy(elements = listOf(sampleElement(1, text = "0:12 / 0:45")))
        val timing = SmartWorkflows.extractPlaybackTiming(withMetaSnap)
        assertNotNull(timing)
        assertEquals(12, timing?.elapsedSec)
        assertEquals(45, timing?.totalSec)
    }

    @Test
    fun `voice segment merge deduplicates and filters noise`() {
        assertFalse(VoiceRecognizerManager.isMeaningfulSpeech(" . "))
        assertTrue(VoiceRecognizerManager.isMeaningfulSpeech("Oi"))
        val merged = VoiceRecognizerManager.mergeSegments(
            listOf("Abre o WhatsApp", "Abre o WhatsApp e procura", "a conversa do João")
        )
        assertEquals("Abre o WhatsApp e procura a conversa do João", merged)
    }

    @Test
    fun `routing prioritizes verified functional models with lowest latency and excludes incompatible or failed models`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = IaIiDatabase.getInstance(context)
        val registry = EngineRegistry(db.engineConfigDao(), SecureKeyRepository(context), db.modelCatalogDao())
        val orchestrator = AiOrchestrator(registry, PreferencesRepository(context))

        val configs = listOf(
            EngineConfig("gemini", "Gemini", EngineType.GOOGLE_GEMINI, EngineType.GOOGLE_GEMINI.defaultBaseUrl, "gemini-bad", true, 1, hasApiKey = true),
            EngineConfig("groq", "Groq", EngineType.GROQ, EngineType.GROQ.defaultBaseUrl, "llama-fast", true, 2, hasApiKey = true)
        )
        val catalog = mapOf(
            "gemini" to listOf(
                ModelCatalogItem("gemini", "gemini-bad", ModelHealthStatus.API_KEY_ERROR, 0L),
                ModelCatalogItem("gemini", "gemini-slow-ok", ModelHealthStatus.FUNCTIONAL, 650L),
                ModelCatalogItem("gemini", "embed-only", ModelHealthStatus.INCOMPATIBLE, 0L, supportsGeneration = false)
            ),
            "groq" to listOf(
                ModelCatalogItem("groq", "llama-fast", ModelHealthStatus.FUNCTIONAL, 120L),
                ModelCatalogItem("groq", "llama-quota", ModelHealthStatus.QUOTA_EXHAUSTED, 0L, cooldownUntilMs = 999_999L)
            )
        )

        val candidates = orchestrator.buildRoutingCandidates(
            configs = configs,
            catalogByEngine = catalog,
            autoSelect = true,
            manualEngineId = "",
            autoFallback = true,
            nowMs = 1000L
        )
        assertTrue(candidates.isNotEmpty())
        assertEquals("llama-fast", candidates.first().modelId)
        assertEquals("gemini-slow-ok", candidates[1].modelId)
        assertFalse(candidates.any { it.modelId == "embed-only" })
        assertFalse(candidates.any { it.modelId == "gemini-bad" })
        assertFalse(candidates.any { it.modelId == "llama-quota" })
        assertEquals(VoiceProviderPreset.OPENAI, VoiceProviderPreset.fromId("openai"))
    }
}
