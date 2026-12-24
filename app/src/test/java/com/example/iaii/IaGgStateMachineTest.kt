package com.example.iaii

import com.example.iaii.accessibility.ScreenBounds
import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.ai.PromptBuilder
import com.example.iaii.execution.ChoiceOption
import com.example.iaii.execution.TaskState
import com.example.iaii.execution.TaskStateMachine
import com.example.iaii.navigation.ChoiceResolution
import com.example.iaii.navigation.IntentUnderstanding
import com.example.iaii.navigation.ResolvedIntent
import com.example.iaii.navigation.ScreenPhase
import com.example.iaii.navigation.ScreenStateAnalyzer
import com.example.iaii.navigation.SmartWorkflows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IaGgStateMachineTest {

    private fun el(
        id: Int,
        text: String = "",
        role: String = "Botão",
        clickable: Boolean = true,
        editable: Boolean = false,
        top: Int = 200
    ) = ScreenElement(
        id = id,
        text = text,
        contentDescription = "",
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
        isListItem = false,
        depth = 1,
        bounds = ScreenBounds(0, top, 1080, top + 120)
    )

    private fun snap(pkg: String, elements: List<ScreenElement>) = ScreenSnapshot(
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
    fun `state machine completes Play Store lifecycle and forbids re-searching Play Store once open`() {
        val sm = TaskStateMachine()
        sm.startTask(
            originalCommand = "GG, vai na Play Store e instala Mini Militia.",
            interpretedIntent = "PlayStoreInstall",
            targetAppName = "Play Store",
            targetPackage = SmartWorkflows.PLAY_STORE_PACKAGE,
            finalGoal = "Instalar Mini Militia na Play Store"
        )
        sm.transition(TaskState.OPENING_APP)
        assertFalse(sm.context.isTargetAppReferenceForbidden("Play Store"))

        sm.confirmAppOpen("Play Store", SmartWorkflows.PLAY_STORE_PACKAGE)
        assertTrue(sm.context.appConfirmedOpen)
        assertTrue(sm.context.shouldSkipOpenApp(SmartWorkflows.PLAY_STORE_PACKAGE))
        assertTrue(sm.context.isTargetAppReferenceForbidden("Play Store"))
        assertTrue(sm.context.isTargetAppReferenceForbidden("google play"))
        assertTrue(sm.context.isTargetAppReferenceForbidden("playstore"))
        assertFalse(sm.context.isTargetAppReferenceForbidden("Mini Militia"))

        sm.confirmSearchSubmitted("Mini Militia")
        assertTrue(sm.context.isStageCompleted(TaskStateMachine.STAGE_OPEN_APP))
        assertTrue(sm.context.isStageCompleted(TaskStateMachine.STAGE_SEARCH))

        sm.confirmResultsFound(listOf("Mini Militia Classic", "Mini Militia - Doodle Army 2"))
        assertEquals(TaskState.READING_RESULTS, sm.context.currentState)

        sm.confirmUserChoice("Mini Militia Classic")
        assertEquals("Mini Militia Classic", sm.context.userChoice)

        sm.confirmInstallStarted("Mini Militia Classic")
        assertTrue(sm.context.installConfirmedStarted)

        val promptCtx = sm.context.toPromptContext()
        assertTrue(promptCtx.contains("JA_ABERTA_E_CONFIRMADA"))
        assertTrue(promptCtx.contains("OPEN_APP_CONFIRMED"))
        assertTrue(promptCtx.contains("SEARCH_SUBMITTED"))
        assertTrue(promptCtx.contains("Mini Militia Classic"))

        sm.complete("Mini Militia Classic já está instalado.")
        assertEquals(TaskState.COMPLETED, sm.context.currentState)
        assertFalse(sm.context.isActive)
    }

    @Test
    fun `state machine supports pause, resume preserving completed stages, and cancel`() {
        val sm = TaskStateMachine()
        sm.startTask("Instala Mini Militia", "PlayStoreInstall", "Play Store")
        sm.confirmAppOpen("Play Store", SmartWorkflows.PLAY_STORE_PACKAGE)
        sm.confirmSearchSubmitted("Mini Militia")
        sm.transition(TaskState.WAITING_RESULTS)

        sm.pause("Espera um pouco")
        assertEquals(TaskState.PAUSED, sm.context.currentState)
        assertTrue(sm.context.isPaused)
        assertTrue(sm.context.isStageCompleted(TaskStateMachine.STAGE_OPEN_APP))
        assertTrue(sm.context.isStageCompleted(TaskStateMachine.STAGE_SEARCH))

        sm.resume()
        assertEquals(TaskState.WAITING_RESULTS, sm.context.currentState)
        assertFalse(sm.context.isPaused)
        assertTrue(sm.context.isStageCompleted(TaskStateMachine.STAGE_SEARCH))

        sm.cancel("Cancelada pelo utilizador.")
        assertEquals(TaskState.CANCELLED, sm.context.currentState)
        assertFalse(sm.context.isActive)
    }

    @Test
    fun `state machine detects infinite navigation cycles`() {
        val sm = TaskStateMachine()
        sm.startTask("Teste ciclo", "DelegateToAi", "Play Store")
        assertFalse(sm.recordStepSignatureAndDetectCycle("com.android.vending:fp1:instalar"))
        assertFalse(sm.recordStepSignatureAndDetectCycle("com.android.vending:fp1:instalar"))
        assertTrue(sm.recordStepSignatureAndDetectCycle("com.android.vending:fp1:instalar"))
    }

    @Test
    fun `intent understanding recognizes GG wake name without treating GG as an app`() {
        assertTrue(IntentUnderstanding.isAddressedToGg("GG, estás aí?"))
        assertTrue(IntentUnderstanding.isAddressedToGg("IA GG, vamos conversar."))
        assertTrue(IntentUnderstanding.isAddressedToGg("GG, abre a Play Store."))

        val alone = IntentUnderstanding.understand("GG")
        assertTrue(alone is ResolvedIntent.SmallTalkOrQuestion)

        val areYouThere = IntentUnderstanding.understand("GG, estás aí?")
        assertTrue(areYouThere is ResolvedIntent.SmallTalkOrQuestion)

        val letsChat = IntentUnderstanding.understand("IA GG, vamos conversar.")
        assertTrue(letsChat is ResolvedIntent.SmallTalkOrQuestion)

        val openPs = IntentUnderstanding.understand("GG, abre a Play Store.")
        assertTrue("Got $openPs", openPs is ResolvedIntent.OpenApp)
        assertEquals("Play Store", (openPs as ResolvedIntent.OpenApp).appName)

        val cancel = IntentUnderstanding.understand("GG, cancela isso.")
        assertTrue("Got $cancel", cancel is ResolvedIntent.EmergencyStop || cancel is ResolvedIntent.CancelInstallOrTask)

        val cancelInstall = IntentUnderstanding.understand("Cancela a instalação.")
        assertTrue("Got $cancelInstall", cancelInstall is ResolvedIntent.EmergencyStop || cancelInstall is ResolvedIntent.CancelInstallOrTask)

        val pause = IntentUnderstanding.understand("GG, espera um pouco.")
        assertEquals(ResolvedIntent.PauseTask, pause)

        val resume = IntentUnderstanding.understand("GG, continua.")
        assertEquals(ResolvedIntent.ResumeTask, resume)
    }

    @Test
    fun `intent understanding separates informational questions from execution`() {
        val howYt = IntentUnderstanding.understand("GG, como funciona o YouTube?")
        assertTrue("Expected question not open app, got $howYt", howYt is ResolvedIntent.SmallTalkOrQuestion)
        assertTrue((howYt as ResolvedIntent.SmallTalkOrQuestion).quickLocalReply.contains("YouTube"))

        val nowChat = IntentUnderstanding.understand("Agora vamos conversar.")
        assertTrue(nowChat is ResolvedIntent.SmallTalkOrQuestion)

        val explain = IntentUnderstanding.understand("GG, explica-me isso.")
        assertTrue(explain is ResolvedIntent.SmallTalkOrQuestion)

        val whoAreYou = IntentUnderstanding.understand("Como te chamas?")
        assertTrue(whoAreYou is ResolvedIntent.SmallTalkOrQuestion)
        assertTrue((whoAreYou as ResolvedIntent.SmallTalkOrQuestion).quickLocalReply.contains("IA GG"))
    }

    @Test
    fun `intent understanding handles composite Play Store, YouTube and phonetics`() {
        val psComposite = IntentUnderstanding.understand("Abre a Play Store, pesquisa Mini Militia, escolhe o primeiro resultado e instala.")
        assertTrue("Got $psComposite", psComposite is ResolvedIntent.PlayStoreInstall)
        psComposite as ResolvedIntent.PlayStoreInstall
        assertEquals("Mini Militia", psComposite.appName)
        assertTrue(psComposite.autoSelectFirst)

        val ytSearchOnly = IntentUnderstanding.understand("GG, vai no Iutube e pesquisa Leviano.")
        assertTrue("Got $ytSearchOnly", ytSearchOnly is ResolvedIntent.SearchInApp)
        ytSearchOnly as ResolvedIntent.SearchInApp
        assertEquals("YouTube", ytSearchOnly.appName)
        assertFalse(ytSearchOnly.openFirstResult)

        val ytPlayFirst = IntentUnderstanding.understand("Vai no YouTube, pesquisa Leviano, abre o primeiro vídeo e depois espera.")
        assertTrue("Got $ytPlayFirst", ytPlayFirst is ResolvedIntent.SearchInApp)
        assertTrue((ytPlayFirst as ResolvedIntent.SearchInApp).openFirstResult)
    }

    @Test
    fun `resolveChoiceAction understands first, last, classic, none, search another and cancel`() {
        val opts = listOf(
            ChoiceOption(1, "Mini Militia Classic", 0, 200, 1080, 320),
            ChoiceOption(2, "Mini Militia - Doodle Army 2", 0, 340, 1080, 460),
            ChoiceOption(3, "Mini Militia Lite", 0, 480, 1080, 600)
        )
        assertEquals(1, (IntentUnderstanding.resolveChoiceAction("O primeiro.", opts) as ChoiceResolution.Selected).option.index)
        assertEquals(3, (IntentUnderstanding.resolveChoiceAction("O último.", opts) as ChoiceResolution.Selected).option.index)
        assertEquals(1, (IntentUnderstanding.resolveChoiceAction("O clássico.", opts) as ChoiceResolution.Selected).option.index)
        assertEquals(ChoiceResolution.RejectNone, IntentUnderstanding.resolveChoiceAction("Nenhum.", opts))
        assertEquals(ChoiceResolution.SearchAnother, IntentUnderstanding.resolveChoiceAction("Pesquisa outro.", opts))
        assertEquals(ChoiceResolution.Cancel, IntentUnderstanding.resolveChoiceAction("Cancela.", opts))
    }

    @Test
    fun `simulated slow loading, missing elements, and app switch states are classified accurately`() {
        val loadingSnap = snap("com.android.vending", listOf(el(1, text = "A carregar...", role = "ProgressBar")))
        assertEquals(ScreenPhase.LOADING, ScreenStateAnalyzer.analyze(loadingSnap, "com.android.vending"))

        val wrongAppSnap = snap("com.android.launcher", listOf(el(1, text = "Play Store")))
        assertEquals(ScreenPhase.APP_OPENING, ScreenStateAnalyzer.analyze(wrongAppSnap, "com.android.vending"))

        val emptyResults = snap("com.android.vending", listOf(el(1, text = "Pesquisar", editable = true)))
        assertTrue(SmartWorkflows.findTopPlayStoreMatches(emptyResults, "Mini Militia").isEmpty())
    }

    @Test
    fun `prompt builder uses IA GG identity and injects task state summary`() {
        assertTrue(PromptBuilder.SYSTEM_PROMPT.contains("IA GG"))
        assertTrue(PromptBuilder.SYSTEM_PROMPT.contains("JA_ABERTA_E_CONFIRMADA"))
        val userPrompt = PromptBuilder.buildUserPrompt(
            command = "GG, vai na Play Store e instala Mini Militia",
            sanitizedScreenSummary = "Resultados visíveis",
            relevantApps = emptyList(),
            recentHistory = emptyList(),
            taskStateSummary = "APP_DE_DESTINO: Play Store [JA_ABERTA_E_CONFIRMADA]"
        )
        assertTrue(userPrompt.contains("ESTADO_ATUAL_DA_TAREFA:"))
        assertTrue(userPrompt.contains("JA_ABERTA_E_CONFIRMADA"))
    }
}
