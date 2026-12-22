package com.example.iaii

import com.example.iaii.execution.ActionPlanParser
import com.example.iaii.execution.ActionType
import com.example.iaii.execution.ActionValidationResult
import com.example.iaii.execution.ActionValidator
import com.example.iaii.execution.AssistantState
import com.example.iaii.execution.CommandQueue
import com.example.iaii.execution.EnqueueResult
import com.example.iaii.execution.PlanParseResult
import com.example.iaii.execution.PlannedAction
import com.example.iaii.security.RiskCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExecutionAndSafetyTest {

    @Test
    fun `parser accepts valid structured JSON and rejects unknown actions`() {
        val validJson = """
            {
              "reply": "A abrir as definições.",
              "needs_clarification": false,
              "clarification_question": "",
              "actions": [
                { "action": "open_app", "target": "Definições", "text": "", "direction": "", "timeout_ms": 0 }
              ]
            }
        """.trimIndent()
        val ok = ActionPlanParser.parse(validJson)
        assertTrue(ok is PlanParseResult.Valid)
        assertEquals(ActionType.OPEN_APP, (ok as PlanParseResult.Valid).plan.actions.first().action)

        val badJson = """
            {
              "reply": "Hack",
              "actions": [
                { "action": "exec_shell", "target": "reboot" }
              ]
            }
        """.trimIndent()
        val fail = ActionPlanParser.parse(badJson)
        assertTrue(fail is PlanParseResult.Invalid)
    }

    @Test
    fun `validator requires confirmation for payments and messages and blocks reboot bypass`() {
        val pay = ActionValidator.validate(
            PlannedAction(ActionType.FIND_AND_CLICK, target = "Confirmar pagamento M-Pesa")
        )
        assertTrue(pay is ActionValidationResult.NeedsConfirmation)
        assertEquals(RiskCategory.PAYMENT, (pay as ActionValidationResult.NeedsConfirmation).category)

        val send = ActionValidator.validate(
            PlannedAction(ActionType.FIND_AND_CLICK, target = "Enviar mensagem")
        )
        assertTrue(send is ActionValidationResult.NeedsConfirmation)
        assertEquals(RiskCategory.SEND_MESSAGE, (send as ActionValidationResult.NeedsConfirmation).category)

        val delete = ActionValidator.validate(
            PlannedAction(ActionType.FIND_AND_CLICK, target = "Apagar conversa")
        )
        assertTrue(delete is ActionValidationResult.NeedsConfirmation)

        val bypass = ActionValidator.validate(
            PlannedAction(ActionType.FIND_AND_CLICK, target = "reboot telemovel")
        )
        assertTrue(bypass is ActionValidationResult.Rejected)
    }

    @Test
    fun `command queue preserves FIFO, rejects contradictory commands, and resets on emergency stop`() {
        val queue = CommandQueue()
        val r1 = queue.enqueue("Liga o Wi-Fi")
        assertTrue(r1 is EnqueueResult.Added)

        val active = queue.pollNext()
        assertEquals("Liga o Wi-Fi", active?.text)

        val contradictory = queue.enqueue("Desliga o Wi-Fi")
        assertTrue(contradictory is EnqueueResult.Rejected)

        val validSecond = queue.enqueue("Abre as Definições")
        assertTrue(validSecond is EnqueueResult.Added)

        queue.setState(AssistantState.EXECUTING)
        queue.clearAllAndReset(AssistantState.READY)
        assertEquals(0, queue.size())
        assertEquals(AssistantState.READY, queue.state.value)
    }
}
