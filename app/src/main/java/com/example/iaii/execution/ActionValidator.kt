package com.example.iaii.execution

import com.example.iaii.security.RiskCategory
import com.example.iaii.security.SafetyPolicy

sealed interface ActionValidationResult {
    data object Approved : ActionValidationResult
    data class NeedsConfirmation(val category: RiskCategory, val reason: String) : ActionValidationResult
    data class Rejected(val reason: String) : ActionValidationResult
}

/**
 * Valida parâmetros, limites e políticas de segurança de cada ação
 * antes de ser enviada ao serviço nativo de acessibilidade ou lançador.
 */
object ActionValidator {

    private val allowedDirections = setOf(
        "up", "down", "left", "right",
        "cima", "baixo", "esquerda", "direita",
        "next", "previous", "seguinte", "anterior"
    )

    fun validate(
        action: PlannedAction,
        screenContext: String = "",
        enforceConfirmation: Boolean = true
    ): ActionValidationResult {
        when (action.action) {
            ActionType.OPEN_APP -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("open_app requer o nome ou pacote da aplicação.")
                }
            }
            ActionType.FIND_AND_CLICK, ActionType.LONG_CLICK, ActionType.VERIFY_ELEMENT -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("${action.action.wireName} requer o texto ou descrição do elemento.")
                }
            }
            ActionType.TYPE_TEXT -> {
                if (action.text.isEmpty()) {
                    return ActionValidationResult.Rejected("type_text requer texto para escrever.")
                }
                if (action.text.length > 500) {
                    return ActionValidationResult.Rejected("type_text excede o limite de 500 caracteres.")
                }
            }
            ActionType.SWIPE, ActionType.SCROLL -> {
                if (action.direction.isNotBlank() && action.direction !in allowedDirections) {
                    return ActionValidationResult.Rejected("Direção inválida: ${action.direction}.")
                }
            }
            ActionType.WAIT -> {
                if (action.timeoutMs < 0L || action.timeoutMs > 10_000L) {
                    return ActionValidationResult.Rejected("wait excede o limite permitido de 10 segundos.")
                }
            }
            ActionType.BACK, ActionType.HOME, ActionType.READ_SCREEN -> Unit
        }

        val assessment = SafetyPolicy.assess(
            actionType = action.action.wireName,
            target = action.target,
            text = action.text,
            screenContext = screenContext
        )
        if (!assessment.allowed) {
            return ActionValidationResult.Rejected(assessment.reason)
        }
        if (assessment.requiresConfirmation && enforceConfirmation) {
            return ActionValidationResult.NeedsConfirmation(assessment.category, assessment.reason)
        }
        return ActionValidationResult.Approved
    }
}
