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

    private val allowedVideoModes = setOf("next", "wait_end", "")

    fun validate(
        action: PlannedAction,
        screenContext: String = "",
        enforceConfirmation: Boolean = true,
        autonomousMode: Boolean = false
    ): ActionValidationResult {
        when (action.action) {
            ActionType.OPEN_APP -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("open_app requer o nome ou pacote da aplicação.")
                }
            }
            ActionType.PLAYSTORE_INSTALL -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("playstore_install requer o nome da aplicação a procurar.")
                }
            }
            ActionType.SEARCH_IN_APP -> {
                if (action.target.isBlank() || action.text.isBlank()) {
                    return ActionValidationResult.Rejected("search_in_app requer a aplicação (target) e o texto a pesquisar (text).")
                }
            }
            ActionType.CONVERSE_WITH_APP -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("converse_with_app requer a aplicação de IA (target).")
                }
            }
            ActionType.SETTINGS_UNINSTALL_APP -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("settings_uninstall_app requer o nome da aplicação a desinstalar.")
                }
                return ActionValidationResult.NeedsConfirmation(
                    category = RiskCategory.DELETE,
                    reason = "Vou abrir as Definições para desinstalar \"${action.target}\" através da confirmação oficial do Android. Confirmas?"
                )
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
            ActionType.CONTINUOUS_VIDEO_NEXT -> {
                if (action.direction.lowercase() !in allowedVideoModes) {
                    return ActionValidationResult.Rejected("Modo de vídeo inválido: ${action.direction}.")
                }
            }
            ActionType.WAIT -> {
                if (action.timeoutMs < 0L || action.timeoutMs > 10_000L) {
                    return ActionValidationResult.Rejected("wait excede o limite permitido de 10 segundos.")
                }
            }
            ActionType.SYSTEM_SETTING_TOGGLE -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("system_setting_toggle requer a definição (ex.: bluetooth, wifi).")
                }
            }
            ActionType.SEARCH_LOCAL_FILES -> {
                if (action.target.isBlank()) {
                    return ActionValidationResult.Rejected("search_local_files requer o tipo ou nome do ficheiro (ex.: pdf).")
                }
            }
            ActionType.BACK, ActionType.HOME, ActionType.READ_SCREEN,
            ActionType.LIKE_VISIBLE_POSTS, ActionType.STOP_LOOP,
            ActionType.PLAY_MUSIC_LOCAL, ActionType.MEDIA_CONTROL,
            ActionType.VOLUME_CONTROL, ActionType.REPEAT_LAST_ACTION,
            ActionType.GO_BACK_CONTEXT -> Unit
        }

        val assessment = SafetyPolicy.assess(
            actionType = action.action.wireName,
            target = action.target,
            text = action.text,
            screenContext = screenContext,
            autonomousMode = autonomousMode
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
