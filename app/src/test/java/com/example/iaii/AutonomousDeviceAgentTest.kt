package com.example.iaii

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.iaii.applications.AppDiscoveryManager
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ActionValidationResult
import com.example.iaii.execution.ActionValidator
import com.example.iaii.execution.AutonomousDeviceAgent
import com.example.iaii.execution.MissionConflictKind
import com.example.iaii.execution.MissionEnqueueResult
import com.example.iaii.execution.MissionPriority
import com.example.iaii.execution.MissionQueue
import com.example.iaii.execution.MissionState
import com.example.iaii.execution.PlannedAction
import com.example.iaii.navigation.ConversationContext
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.NavigationMemoryManager
import com.example.iaii.navigation.ResolvedIntent
import com.example.iaii.security.RiskCategory
import com.example.iaii.security.SafetyPolicy
import com.example.iaii.storage.IaIiDatabase
import com.example.iaii.voice.PiperSherpaEngine
import com.example.iaii.voice.SpeechOutputManager
import com.example.iaii.voice.VoiceModelCatalog
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutonomousDeviceAgentTest {

    private lateinit var db: IaIiDatabase
    private lateinit var memoryManager: NavigationMemoryManager

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, IaIiDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        memoryManager = NavigationMemoryManager(db.navigationMemoryDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `mission queue enforces lifecycle, urgent priority, conflicts and cancel`() {
        val queue = MissionQueue()

        val first = queue.enqueue("Abre o YouTube", priority = MissionPriority.NORMAL)
        assertTrue(first is MissionEnqueueResult.Added)
        val firstMission = (first as MissionEnqueueResult.Added).mission

        val started = queue.startNext()
        assertEquals(firstMission.id, started?.id)
        assertEquals(MissionState.PLANNING, started?.state)

        // Update through formal non-terminal states
        assertEquals(MissionState.RUNNING, queue.updateActive(MissionState.RUNNING)?.state)
        assertEquals(
            MissionState.WAITING_SYSTEM_CONFIRMATION,
            queue.updateActive(MissionState.WAITING_SYSTEM_CONFIRMATION)?.state
        )
        assertEquals(MissionState.VERIFYING, queue.updateActive(MissionState.VERIFYING)?.state)
        assertEquals(MissionState.RECOVERING, queue.updateActive(MissionState.RECOVERING)?.state)
        assertEquals(MissionState.PAUSED, queue.updateActive(MissionState.PAUSED)?.state)

        // Incompatible command against active mission must be rejected when normal priority
        val conflict = queue.enqueue("Fecha o YouTube", priority = MissionPriority.NORMAL, isCurrentlyExecuting = true)
        assertTrue(conflict is MissionEnqueueResult.Rejected)
        assertEquals(
            MissionConflictKind.CONTRADICTORY_ACTION,
            (conflict as MissionEnqueueResult.Rejected).conflictKind
        )

        // Normal queued mission followed by urgent queued mission: urgent moves ahead
        val normal = queue.enqueue("Abre as definições", isCurrentlyExecuting = true) as MissionEnqueueResult.Added
        val urgent = queue.enqueue(
            "Procura os meus ficheiros PDF",
            priority = MissionPriority.URGENT,
            isCurrentlyExecuting = true
        ) as MissionEnqueueResult.Added
        assertEquals(1, urgent.position)
        assertTrue(urgent.acknowledgementPt.contains("prioridade", ignoreCase = true))

        // Cancel normal mission while queued
        assertTrue(queue.cancelMission(normal.mission.id))
        assertEquals(
            MissionState.CANCELLED,
            queue.missions.value.first { it.id == normal.mission.id }.state
        )

        // Complete active mission and verify next dequeued is the urgent one
        assertEquals(MissionState.COMPLETED, queue.updateActive(MissionState.COMPLETED)?.state)
        val nextStarted = queue.startNext()
        assertEquals(urgent.mission.id, nextStarted?.id)

        // Mark failed
        assertEquals(MissionState.FAILED, queue.updateActive(MissionState.FAILED, failureReason = "erro")?.state)
        assertNull(queue.activeMission.value)
    }

    @Test
    fun `conversational music flow asks artist then acknowledges naturally`() {
        val initial = IntentUnderstanding.understand("Quero ouvir uma música.", ConversationContext())
        assertTrue("Expected AskMusicArtist, got $initial", initial is ResolvedIntent.AskMusicArtist)

        val awaitingCtx = ConversationContext().withAwaitingMusicArtist(true)
        val followUp = IntentUnderstanding.understand("Leviano.", awaitingCtx)
        assertTrue("Expected PlayMusicSmart, got $followUp", followUp is ResolvedIntent.PlayMusicSmart)
        val play = followUp as ResolvedIntent.PlayMusicSmart
        assertTrue(play.query.contains("Leviano", ignoreCase = true))
        assertEquals("Ok, relaxa. Eu trato disso.", play.ackPhrase)
    }

    @Test
    fun `new intents parse bluetooth toggle, pdf search and play store category`() {
        val bt = IntentUnderstanding.understand("Abre as definições e liga o Bluetooth", ConversationContext())
        assertTrue("Expected SystemSettingToggle, got $bt", bt is ResolvedIntent.SystemSettingToggle)
        val btIntent = bt as ResolvedIntent.SystemSettingToggle
        assertEquals("bluetooth", btIntent.setting)
        assertTrue(btIntent.enable)

        val pdf = IntentUnderstanding.understand("Procura os meus ficheiros PDF", ConversationContext())
        assertTrue("Expected SearchLocalFiles, got $pdf", pdf is ResolvedIntent.SearchLocalFiles)
        assertTrue((pdf as ResolvedIntent.SearchLocalFiles).queryOrExt.contains("pdf", ignoreCase = true))

        val findApp = IntentUnderstanding.understand("Encontra uma aplicação para editar vídeos", ConversationContext())
        assertTrue("Expected PlayStoreInstall, got $findApp", findApp is ResolvedIntent.PlayStoreInstall)
        assertTrue((findApp as ResolvedIntent.PlayStoreInstall).appName.contains("editar", ignoreCase = true))
    }

    @Test
    fun `navigation memory persists selectors, detects ui change and redacts secrets`() = runBlocking {
        val redacted = NavigationMemoryManager.sanitizeText(
            "login password=1234 api_key=AIzaSyFakeKey1234567890 pin: 9999 ok"
        )
        assertFalse(redacted.contains("1234"))
        assertFalse(redacted.contains("AIzaSyFakeKey1234567890"))
        assertFalse(redacted.contains("9999"))
        assertTrue(redacted.contains("[REDACTADO]"))

        memoryManager.recordSuccess(
            appPackage = "com.android.vending",
            appLabel = "Play Store",
            intentKey = "install",
            screenStage = "details",
            workingSelector = "Instalar",
            strategyUsed = "text_click"
        )
        val prefs = memoryManager.getPreferredSelectors("com.android.vending")
        assertTrue(prefs.contains("Instalar"))

        memoryManager.recordSuccess(
            appPackage = "com.android.vending",
            appLabel = "Play Store",
            intentKey = "install",
            screenStage = "details",
            workingSelector = "Obter",
            strategyUsed = "text_click"
        )
        val summary = memoryManager.getSummaryForApp("com.android.vending")
        assertTrue(summary.contains("UI alterada"))
        assertTrue(summary.contains("Obter"))
    }

    @Test
    fun `safety policy and action validator protect sensitive categories and accept new actions`() {
        val uninstall = SafetyPolicy.assess(
            actionType = "find_and_click",
            target = "Desinstalar Mini Militia",
            autonomousMode = true
        )
        assertTrue(uninstall.requiresConfirmation)
        assertEquals(RiskCategory.DELETE, uninstall.category)

        val shareData = SafetyPolicy.assess(
            actionType = "find_and_click",
            target = "Partilhar dados pessoais",
            autonomousMode = true
        )
        assertTrue(shareData.requiresConfirmation)
        assertEquals(RiskCategory.DATA_SHARING, shareData.category)

        val perm = SafetyPolicy.assess(
            actionType = "find_and_click",
            target = "Alterar palavra passe",
            autonomousMode = true
        )
        assertTrue(perm.requiresConfirmation)
        assertEquals(RiskCategory.PERMISSION_SECURITY, perm.category)

        assertEquals(
            ActionValidationResult.Approved,
            ActionValidator.validate(
                PlannedAction(ActionType.SYSTEM_SETTING_TOGGLE, target = "bluetooth", text = "on")
            )
        )
        assertEquals(
            ActionValidationResult.Approved,
            ActionValidator.validate(
                PlannedAction(ActionType.SEARCH_LOCAL_FILES, target = "pdf", text = "pdf")
            )
        )
    }

    @Test
    fun `voice segmentation, validation, normalization and dual catalog preserve tugao`() {
        val tugao = VoiceModelCatalog.allModels.firstOrNull { it.id == VoiceModelCatalog.TUGAO_MODEL_ID }
        val supertonic = VoiceModelCatalog.allModels.firstOrNull { it.id == VoiceModelCatalog.SUPERTONIC_MODEL_ID }
        assertNotNull("Tugão must remain preserved in catalog", tugao)
        assertNotNull("Supertonic 3 must be registered in catalog", supertonic)
        assertEquals(5, VoiceModelCatalog.supertonicMaleVoices.size)

        val text = "Olá! Isto é um teste de segmentação progressiva para o motor de voz neural da IA GG. " +
            "Vamos garantir que nenhuma palavra é cortada ao meio e que a ordem das frases permanece exacta."
        val segments = SpeechOutputManager.splitIntoSpeechSegments(text, maxCharsPerSegment = 65)
        assertTrue(segments.size >= 2)
        val joined = segments.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        assertEquals(text, joined)

        assertNotNull(PiperSherpaEngine.validateGeneratedSamples(FloatArray(0), 22050))
        assertNotNull(PiperSherpaEngine.validateGeneratedSamples(FloatArray(512) { 0.4f }, 0))
        assertNotNull(PiperSherpaEngine.validateGeneratedSamples(FloatArray(512) { Float.NaN }, 22050))
        assertNotNull(PiperSherpaEngine.validateGeneratedSamples(FloatArray(512) { 0f }, 22050))

        val quiet = FloatArray(1000) { i -> 0.05f * sin(i * 0.2).toFloat() }
        assertNull(PiperSherpaEngine.validateGeneratedSamples(quiet, 22050))
        val boostedPeak = PiperSherpaEngine.normalizeQuietSamplesInPlace(quiet, minPeak = 0.25f, targetPeak = 0.80f)
        assertTrue("Expected boosted peak >= 0.25 (6x cap on 0.05 -> 0.30), got $boostedPeak", boostedPeak >= 0.25f)
        assertTrue(quiet.maxOf { abs(it) } <= 0.99f)

        // Supertonic 7/7 assets detection
        val tmpDir = Files.createTempDirectory("st3_test_").toFile()
        try {
            assertFalse(PiperSherpaEngine.findSupertonicAssets(tmpDir).allReady)
            VoiceModelCatalog.supertonicModel.requiredFiles.forEach { fileName ->
                File(tmpDir, fileName).writeBytes(ByteArray(128) { 1 })
            }
            val found = PiperSherpaEngine.findSupertonicAssets(tmpDir)
            assertTrue("Expected all 7 Supertonic assets ready, missing=${found.missingItems}", found.allReady)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `agent detects urgent and follow-up queue prefixes`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val agent = AutonomousDeviceAgent(
            appDiscoveryManager = AppDiscoveryManager(ctx, db.appIndexDao()),
            navigationMemoryManager = memoryManager
        )
        assertTrue(agent.isUrgentCommand("urgente abre as definições"))
        assertTrue(agent.isQueuedFollowUpCommand("depois abre o YouTube"))
        assertEquals(
            "abre o YouTube",
            agent.stripQueuePrefix("depois abre o YouTube")
        )
    }
}
