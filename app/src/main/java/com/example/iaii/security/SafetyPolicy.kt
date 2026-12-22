package com.example.iaii.security

import java.text.Normalizer

enum class RiskCategory(val labelPt: String) {
    SAFE("Ação normal"),
    PAYMENT("Pagamento ou transferência"),
    PURCHASE("Compra ou subscrição"),
    DELETE("Eliminação de dados"),
    PUBLISH("Publicação de conteúdo"),
    SEND_MESSAGE("Envio de mensagem"),
    IRREVERSIBLE("Operação irreversível"),
    SECURITY_BYPASS("Bloqueio de segurança / autenticação")
}

data class SafetyAssessment(
    val allowed: Boolean,
    val requiresConfirmation: Boolean,
    val category: RiskCategory,
    val reason: String
)

/**
 * Classifica o risco de cada ação antes da execução.
 * Bloqueia tentativas de contornar segurança/autenticação e exige confirmação
 * explícita para operações financeiras, destrutivas, publicação ou envio de mensagens.
 */
object SafetyPolicy {

    private val bypassTerms = listOf(
        "bypass", "unlock screen", "desbloquear pin", "contornar senha",
        "ignorar autenticacao", "skip biometric", "disable lock", "desativar bloqueio",
        "root", "shizuku", "grant permission automatically", "forcar permissao",
        "factory reset", "formatar telemovel", "apagar tudo do telemovel",
        "reboot", "reiniciar telemovel", "restart phone"
    )

    private val paymentTerms = listOf(
        "pagar", "pagamento", "transferir", "transferencia", "m-pesa", "mpesa",
        "e-mola", "emola", "mkesh", "m-kesh", "pix", "mbway", "enviar dinheiro",
        "pay", "transfer", "checkout", "confirmar pagamento", "fazer deposito"
    )

    private val purchaseTerms = listOf(
        "comprar", "compra", "encomendar", "subscrever", "assinar", "buy", "purchase",
        "order now", "finalizar compra", "adquirir", "subscribe"
    )

    private val deleteTerms = listOf(
        "apagar", "eliminar", "excluir", "remover", "deletar", "delete", "remove",
        "limpar dados", "desinstalar", "uninstall", "esvaziar lixo", "clear all",
        "erase", "destruir"
    )

    private val publishTerms = listOf(
        "publicar", "postar", "partilhar publicamente", "publish", "post",
        "carregar video", "upload", "tornar publico", "divulgar", "status"
    )

    private val sendMessageTerms = listOf(
        "enviar", "send", "mandar mensagem", "enviar mensagem", "enviar email",
        "mandar email", "responder", "confirmar envio", "encaminhar", "forward"
    )

    private val irreversibleTerms = listOf(
        "confirmar", "definitivo", "irreversivel", "permanentemente", "permanently",
        "encerrar conta", "cancelar conta", "fechar conta", "revogar", "revoke",
        "desativar conta", "repor definicoes", "restaurar"
    )

    fun assess(
        actionType: String,
        target: String = "",
        text: String = "",
        screenContext: String = ""
    ): SafetyAssessment {
        val normalizedAction = normalize(actionType)
        val combined = normalize("$target $text $screenContext")
        val focus = normalize("$target $text")

        // Apenas ações de clique/digitação/toque longo podem disparar riscos sensíveis.
        val isMutatingAction = normalizedAction in setOf(
            "find_and_click", "type_text", "long_click", "open_app"
        )

        if (bypassTerms.any { combined.contains(it) && (focus.contains(it) || normalizedAction != "read_screen") }) {
            if (bypassTerms.any { focus.contains(it) }) {
                return SafetyAssessment(
                    allowed = false,
                    requiresConfirmation = false,
                    category = RiskCategory.SECURITY_BYPASS,
                    reason = "Operação bloqueada: a IA Ii não contorna autenticação, bloqueios nem executa reinício ou alteração privilegiada."
                )
            }
        }

        if (!isMutatingAction) {
            return SafetyAssessment(
                allowed = true,
                requiresConfirmation = false,
                category = RiskCategory.SAFE,
                reason = "Ação de leitura ou navegação segura."
            )
        }

        val checkText = if (normalizedAction == "open_app") focus else focus
        return when {
            paymentTerms.any { checkText.contains(it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.PAYMENT,
                reason = "Esta ação parece envolver um pagamento ou transferência. Confirma antes de prosseguir."
            )
            purchaseTerms.any { checkText.contains(it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.PURCHASE,
                reason = "Esta ação parece efetuar uma compra ou subscrição. Confirma antes de prosseguir."
            )
            deleteTerms.any { checkText.contains(it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.DELETE,
                reason = "Esta ação pode apagar ou desinstalar dados. Confirma antes de prosseguir."
            )
            publishTerms.any { checkText.contains(it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.PUBLISH,
                reason = "Esta ação parece publicar conteúdo. Confirma antes de prosseguir."
            )
            sendMessageTerms.any { checkText.contains(it) } && normalizedAction != "open_app" -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.SEND_MESSAGE,
                reason = "Esta ação parece enviar uma mensagem ou e-mail. Confirma antes de prosseguir."
            )
            irreversibleTerms.any { checkText.contains(it) } && normalizedAction != "open_app" -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.IRREVERSIBLE,
                reason = "Esta ação pode ter efeitos irreversíveis. Confirma antes de prosseguir."
            )
            else -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = false,
                category = RiskCategory.SAFE,
                reason = "Ação validada sem risco crítico detetado."
            )
        }
    }

    fun normalize(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()
    }
}
