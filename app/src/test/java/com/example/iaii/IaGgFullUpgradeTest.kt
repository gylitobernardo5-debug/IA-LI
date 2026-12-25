package com.example.iaii

import android.content.Context
import android.media.AudioDeviceInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.execution.FailureMemoryManager
import com.example.iaii.media.MusicControlManager
import com.example.iaii.navigation.ConversationContext
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.ResolvedIntent
import com.example.iaii.navigation.SmartWorkflows
import com.example.iaii.storage.FailureMemoryEntity
import com.example.iaii.storage.IaIiDatabase
import com.example.iaii.storage.UserSettings
import com.example.iaii.ui.VoiceMotorDialog
import com.example.iaii.voice.AudioInputKind
import com.example.iaii.voice.AudioInputManager
import com.example.iaii.voice.SpeechOutputManager
import com.example.iaii.voice.VoiceModelCatalog
import com.example.iaii.voice.VoiceModelManager
import com.example.iaii.voice.VoiceModelStatus
import com.example.ui.theme.IaIiTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IaGgFullUpgradeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun naturalPortugueseCommandsAndContextResolution() {
        val ctx = ConversationContext()
            .withMusic("Leviano", artist = "Leviano")
            .withApp("Mini Militia", null)

        val localMusic = IntentUnderstanding.understand("vai aos meus ficheiros procurar essa música", ctx)
        assertTrue(localMusic is ResolvedIntent.PlayMusicSmart)
        localMusic as ResolvedIntent.PlayMusicSmart
        assertEquals("local", localMusic.source)
        assertEquals("Leviano", localMusic.query)

        val hearArtist = IntentUnderstanding.understand("quero ouvir o Leviano")
        assertTrue(hearArtist is ResolvedIntent.PlayMusicSmart)
        assertEquals("Leviano", (hearArtist as ResolvedIntent.PlayMusicSmart).query)

        val putMusic = IntentUnderstanding.understand("põe uma música")
        assertTrue(putMusic is ResolvedIntent.PlayMusicSmart)

        val installRef = IntentUnderstanding.understand("baixa essa aplicação", ctx)
        assertTrue(installRef is ResolvedIntent.PlayStoreInstall)
        assertEquals("Mini Militia", (installRef as ResolvedIntent.PlayStoreInstall).appName)

        assertEquals(ResolvedIntent.MediaControl("pause"), IntentUnderstanding.understand("pausa a música"))
        assertEquals(ResolvedIntent.MediaControl("resume"), IntentUnderstanding.understand("continua a música"))
        assertEquals(ResolvedIntent.MediaControl("next"), IntentUnderstanding.understand("próxima música"))
        assertEquals(ResolvedIntent.MediaControl("previous"), IntentUnderstanding.understand("música anterior"))
        assertEquals(ResolvedIntent.MediaControl("stop"), IntentUnderstanding.understand("pára a música"))
        assertEquals(ResolvedIntent.VolumeControl("up"), IntentUnderstanding.understand("aumenta o volume"))
        assertEquals(ResolvedIntent.VolumeControl("down"), IntentUnderstanding.understand("diminui o volume"))
        assertEquals(ResolvedIntent.RepeatLastAction, IntentUnderstanding.understand("faz outra vez"))
        assertEquals(ResolvedIntent.GoBackContext, IntentUnderstanding.understand("volta"))
    }

    @Test
    fun playStoreDistinguishesFreeFireMaxFromNormalAndBoostsDeveloper() {
        val snapshot = ScreenSnapshot(
            packageName = SmartWorkflows.PLAY_STORE_PACKAGE,
            windowTitle = "Play Store",
            isDialog = false,
            elements = listOf(
                ScreenElement(
                    id = 1,
                    text = "Free Fire • Garena International I",
                    contentDescription = "",
                    viewId = "",
                    role = "Cartão",
                    isClickable = true,
                    isLongClickable = false,
                    isEditable = false,
                    isScrollable = false,
                    isCheckable = false,
                    isChecked = false,
                    isSelected = false,
                    isEnabled = true,
                    isPassword = false,
                    isListItem = true,
                    depth = 1,
                    bounds = ScreenBounds(0, 100, 720, 220)
                ),
                ScreenElement(
                    id = 2,
                    text = "Free Fire MAX • Garena International I",
                    contentDescription = "",
                    viewId = "",
                    role = "Cartão",
                    isClickable = true,
                    isLongClickable = false,
                    isEditable = false,
                    isScrollable = false,
                    isCheckable = false,
                    isChecked = false,
                    isSelected = false,
                    isEnabled = true,
                    isPassword = false,
                    isListItem = true,
                    depth = 1,
                    bounds = ScreenBounds(0, 260, 720, 380)
                )
            ),
            tabs = emptyList(),
            canScrollUp = false,
            canScrollDown = true,
            canScrollLeft = false,
            canScrollRight = false,
            fingerprint = "fp_ff",
            capturedAtMs = 1L
        )

        val maxMatches = SmartWorkflows.findTopPlayStoreMatches(snapshot, "Free Fire MAX", maxCount = 2)
        assertTrue(maxMatches.isNotEmpty())
        assertTrue(maxMatches.first().displayLabel.contains("MAX"))

        val normalMatches = SmartWorkflows.findTopPlayStoreMatches(snapshot, "Free Fire", maxCount = 2)
        assertTrue(normalMatches.isNotEmpty())
        assertFalse(normalMatches.first().displayLabel.contains("MAX"))
    }

    @Test
    fun musicControlMatchesQueryAccurately() {
        assertTrue(MusicControlManager.matchesQuery("Saudade (feat. Leviano)", "Artista", "leviano"))
        assertTrue(MusicControlManager.matchesQuery("Qualquer Faixa", "Artista", ""))
        assertFalse(MusicControlManager.matchesQuery("Outro Nome", "Outro", "mozambique"))
    }

    @Test
    fun failureMemoryPersistenceAndStrategyRecommendation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, IaIiDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val manager = FailureMemoryManager(db.failureMemoryDao())
            manager.recordFailure(
                taskType = "search_in_app",
                appPackage = SmartWorkflows.YOUTUBE_PACKAGE,
                appLabel = "YouTube",
                stage = "read_results",
                failureKind = "empty_accessibility_tree",
                attemptedStrategy = FailureMemoryManager.STRATEGY_ACCESSIBILITY_TREE
            )
            manager.recordFailure(
                taskType = "search_in_app",
                appPackage = SmartWorkflows.YOUTUBE_PACKAGE,
                appLabel = "YouTube",
                stage = "read_results",
                failureKind = "empty_accessibility_tree",
                attemptedStrategy = FailureMemoryManager.STRATEGY_ACCESSIBILITY_TREE
            )
            assertTrue(manager.shouldPreferOcrFallback("search_in_app", SmartWorkflows.YOUTUBE_PACKAGE, "read_results"))
            val recommended = manager.recommendStrategy("search_in_app", SmartWorkflows.YOUTUBE_PACKAGE, "read_results")
            assertEquals(FailureMemoryManager.STRATEGY_OCR_VISION, recommended)

            manager.clearAll()
            assertFalse(manager.shouldPreferOcrFallback("search_in_app", SmartWorkflows.YOUTUBE_PACKAGE, "read_results"))
        } finally {
            db.close()
        }
    }

    @Test
    fun failureMemorySelectBestStrategyHandlesSuccessHistory() {
        val records = listOf(
            FailureMemoryEntity(
                taskType = "playstore_install",
                appPackage = SmartWorkflows.PLAY_STORE_PACKAGE,
                appLabel = "Play Store",
                stage = "read_results",
                failureKind = "",
                attemptedStrategy = FailureMemoryManager.STRATEGY_OCR_VISION,
                successfulStrategy = FailureMemoryManager.STRATEGY_OCR_VISION,
                failureCount = 0,
                successCount = 3,
                lastAttemptMs = 100L
            )
        )
        assertEquals(
            FailureMemoryManager.STRATEGY_OCR_VISION,
            FailureMemoryManager.selectBestStrategy(records, FailureMemoryManager.DEFAULT_STRATEGIES)
        )
    }

    @Test
    fun voiceModelCatalogAndHelpersAreVerifiedAndSafe() {
        val tugao = VoiceModelCatalog.defaultModel
        assertEquals("vits-piper-pt_PT-tugao-medium", tugao.id)
        assertEquals("pt-PT", tugao.languageTag)
        assertEquals("Masculino", tugao.gender)
        assertFalse(tugao.supportsBreathTags)
        assertFalse("Local folder must avoid diacritics", tugao.localFolderName.contains("ã"))
        assertTrue(tugao.downloadUrl.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/"))

        val required = VoiceModelManager.calculateRequiredFreeBytes(tugao.approximateSizeBytes)
        assertTrue(required > tugao.approximateSizeBytes)

        val temp = File.createTempFile("iagg_sha_test", ".bin")
        try {
            temp.writeText("IA GG")
            val sha = VoiceModelManager.computeSha256(temp)
            assertEquals(64, sha.length)
        } finally {
            temp.delete()
        }
    }

    @Test
    fun audioInputClassificationAndMaleVoiceNameHints() {
        assertEquals(AudioInputKind.INTERNAL_MIC, AudioInputManager.classifyDeviceType(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertEquals(AudioInputKind.BLUETOOTH, AudioInputManager.classifyDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(AudioInputKind.WIRED_HEADSET, AudioInputManager.classifyDeviceType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(AudioInputKind.USB, AudioInputManager.classifyDeviceType(AudioDeviceInfo.TYPE_USB_HEADSET))

        assertTrue(SpeechOutputManager.isMaleVoiceName("pt-pt-x-ptd-local"))
        assertTrue(SpeechOutputManager.isMaleVoiceName("tugao-male-medium"))
        assertFalse(SpeechOutputManager.isMaleVoiceName("pt-pt-x-ptf-local"))
    }

    @Test
    fun voiceMotorDialogShowsPrefilledPhraseAndActions() {
        var testedPhrase = ""
        var restored = false

        composeRule.setContent {
            IaIiTheme {
                VoiceMotorDialog(
                    settings = UserSettings(),
                    activeEngineLabel = "Android TTS Masculino (calibrado)",
                    fallbackNotice = "Runtime nativo indisponível neste build.",
                    isSpeaking = false,
                    nativeVoices = emptyList(),
                    modelStatus = VoiceModelStatus(),
                    onDismiss = {},
                    onSelectMode = {},
                    onSelectNativeVoice = {},
                    onSpeechRateChange = {},
                    onPitchChange = {},
                    onTestPhrase = { testedPhrase = it },
                    onStopPlayback = {},
                    onRestoreDefaults = { restored = true },
                    onStartDownload = {},
                    onCancelDownload = {},
                    onDeleteModel = {}
                )
            }
        }

        composeRule.onNodeWithText("Motor de Voz").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_motor_test_button").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(SpeechOutputManager.DEFAULT_TEST_PHRASE, testedPhrase)
        assertNotNull(composeRule.onNodeWithTag("voice_model_download_button"))
        composeRule.onNodeWithTag("voice_motor_restore_button").performScrollTo().performClick()
        assertTrue(restored)
    }

    @Test
    fun sherpaOnnxCatalogAndModelAssetVerificationWorkAccurately() {
        assertEquals(
            "Olá, estou pronto. Sou o GG, o teu assistente. Diz-me o que queres fazer.",
            SpeechOutputManager.DEFAULT_TEST_PHRASE
        )
        assertEquals("2.0.4", VoiceModelCatalog.SHERPA_ONNX_VERSION)
        assertEquals(64, VoiceModelCatalog.SHERPA_ONNX_AAR_SHA256.length)
        assertEquals(64, VoiceModelCatalog.TUGAO_ARCHIVE_SHA256.length)

        val tempDir = java.nio.file.Files.createTempDirectory("iagg_assets_test_").toFile()
        try {
            val missing = com.example.iaii.voice.PiperSherpaEngine.findModelAssets(tempDir)
            assertFalse(missing.allReady)
            assertTrue(missing.missingItems.isNotEmpty())

            // Simula ficheiros extraídos completos com tamanho > 1 MB para .onnx
            File(tempDir, "pt_PT-tugao-medium.onnx").writeBytes(ByteArray(1_100_000))
            File(tempDir, "tokens.txt").writeText("_ 0\na 1\n")
            File(tempDir, "pt_PT-tugao-medium.onnx.json").writeText("{}")
            val espeak = File(tempDir, "espeak-ng-data").apply { mkdirs() }
            File(espeak, "phontab").writeBytes(byteArrayOf(1))
            File(espeak, "phondata").writeBytes(byteArrayOf(1))
            File(espeak, "phonindex").writeBytes(byteArrayOf(1))
            File(espeak, "pt_dict").writeBytes(byteArrayOf(1))

            val ready = com.example.iaii.voice.PiperSherpaEngine.findModelAssets(tempDir)
            assertTrue(ready.allReady)
            assertTrue(ready.hasPortugueseDict)
            assertTrue(ready.missingItems.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun voiceMotorDialogShowsExtractButtonWhenArchivePreserved() {
        var extractClicked = false
        composeRule.setContent {
            IaIiTheme {
                VoiceMotorDialog(
                    settings = UserSettings(),
                    activeEngineLabel = "Android TTS Masculino (alternativa)",
                    fallbackNotice = "Falta extrair o arquivo existente.",
                    isSpeaking = false,
                    nativeVoices = emptyList(),
                    modelStatus = VoiceModelStatus(
                        state = com.example.iaii.voice.VoiceModelState.ARCHIVE_ONLY,
                        extractedReady = false,
                        missingAssets = listOf("pt_PT-tugao-medium.onnx", "tokens.txt", "espeak-ng-data")
                    ),
                    onDismiss = {},
                    onSelectMode = {},
                    onSelectNativeVoice = {},
                    onSpeechRateChange = {},
                    onPitchChange = {},
                    onTestPhrase = {},
                    onStopPlayback = {},
                    onRestoreDefaults = {},
                    onStartDownload = { extractClicked = true },
                    onCancelDownload = {},
                    onDeleteModel = {}
                )
            }
        }
        composeRule.onNodeWithTag("voice_model_extract_button").performScrollTo().assertIsDisplayed().performClick()
        assertTrue(extractClicked)
    }
}
