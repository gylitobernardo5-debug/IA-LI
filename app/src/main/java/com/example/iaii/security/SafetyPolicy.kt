package com.example.iaii.security

import java.text.Normalizer

enum class RiskCategory(val labelPt: String) {
    SAFE("Ação normal"),
    PAYMENT("Pagamento ou transferência"),
    PURCHASE("Compra ou subscrição"),
    DELETE("Eliminação de dados"),
    PUBLISH("Publicação de conteúdo"),
    SEND_MESSAGE("Envio de mensagem"),
    DATA_SHARING("Partilha de dados pessoais"),
    PERMISSION_SECURITY("Alteração de segurança ou permissão"),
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
 * No modo autónomo, ações rotineiras (incluindo envio de mensagens normais e publicações simples)
 * podem executar diretamente, enquanto operações críticas (pagamentos, compras, eliminação,
 * irreversíveis) continuam SEMPRE a exigir confirmação explícita e bypasses permanecem bloqueados.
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

    private val dataSharingTerms = listOf(
        "partilha dados pessoais", "partilhar dados pessoais", "enviar dados pessoais",
        "enviar documentos", "partilhar contacto", "share personal data", "send id",
        "enviar bi", "numero de conta", "dados bancarios"
    )

    private val permissionSecurityTerms = listOf(
        "conceder permissao", "alterar seguranca", "alterar palavra passe",
        "mudar senha", "desativar antivirus", "desativar protecao",
        "fontes desconhecidas", "unknown sources", "developer options",
        "opcoes de programador", "admin do dispositivo", "device admin"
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
        screenContext: String = "",
        autonomousMode: Boolean = false
    ): SafetyAssessment {
        val normalizedAction = normalize(actionType)
        val combined = normalize("$target $text $screenContext")
        val focus = normalize("$target $text")

        val isMutatingAction = normalizedAction in setOf(
            "find_and_click", "type_text", "long_click", "open_app",
            "playstore_install", "like_visible_posts"
        )

        if (bypassTerms.any { combined.contains(it) && (focus.contains(it) || normalizedAction != "read_screen") }) {
            if (bypassTerms.any { focus.contains(it) }) {
                return SafetyAssessment(
                    allowed = false,
                    requiresConfirmation = false,
                    category = RiskCategory.SECURITY_BYPASS,
                    reason = "Operação bloqueada: a IA GG não contorna autenticação, bloqueios nem executa reinício ou alteração privilegiada."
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

        // Operações sempre protegidas, mesmo em modo autónomo.
        return when {
            paymentTerms.any { containsTerm(focus, it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.PAYMENT,
                reason = "Esta ação parece envolver um pagamento ou transferência. Confirma antes de prosseguir."
            )
            purchaseTerms.any { containsTerm(focus, it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.PURCHASE,
                reason = "Esta ação parece efetuar uma compra ou subscrição. Confirma antes de prosseguir."
            )
            deleteTerms.any { containsTerm(focus, it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.DELETE,
                reason = "Esta ação pode apagar ou desinstalar dados. Confirma antes de prosseguir."
            )
            dataSharingTerms.any { focus.contains(it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.DATA_SHARING,
                reason = "Esta ação envolve partilha de dados pessoais. Confirma antes de prosseguir."
            )
            permissionSecurityTerms.any { focus.contains(it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.PERMISSION_SECURITY,
                reason = "Esta ação altera definições de segurança ou permissões. Confirma antes de prosseguir."
            )
            irreversibleTerms.any { containsTerm(focus, it) } && normalizedAction != "open_app" -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = true,
                category = RiskCategory.IRREVERSIBLE,
                reason = "Esta ação pode ter efeitos irreversíveis. Confirma antes de prosseguir."
            )
            publishTerms.any { containsTerm(focus, it) } -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = !autonomousMode,
                category = RiskCategory.PUBLISH,
                reason = if (autonomousMode) {
                    "Modo autónomo ativo: publicação autorizada sem confirmação extra."
                } else {
                    "Esta ação parece publicar conteúdo. Confirma antes de prosseguir."
                }
            )
            sendMessageTerms.any { containsTerm(focus, it) } && normalizedAction != "open_app" -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = !autonomousMode,
                category = RiskCategory.SEND_MESSAGE,
                reason = if (autonomousMode) {
                    "Modo autónomo ativo: envio de mensagem autorizado sem confirmação extra."
                } else {
                    "Esta ação parece enviar uma mensagem ou e-mail. Confirma antes de prosseguir."
                }
            )
            else -> SafetyAssessment(
                allowed = true,
                requiresConfirmation = false,
                category = RiskCategory.SAFE,
                reason = "Ação validada sem risco crítico detetado."
            )
        }
    }

    private fun containsTerm(normalizedText: String, term: String): Boolean {
        val pattern = "\\b${Regex.escape(term)}\\b"
        return Regex(pattern).containsMatchIn(normalizedText)
    }

    fun normalize(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()
    }
}
