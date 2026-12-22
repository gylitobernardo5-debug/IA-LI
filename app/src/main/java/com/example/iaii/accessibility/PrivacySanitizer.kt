package com.example.iaii.accessibility

/**
 * Reduz exposição de dados pessoais e sensíveis antes de enviar
 * contexto estrutural aos motores de IA.
 */
object PrivacySanitizer {

    private val cardNumberRegex = Regex("\\b(?:\\d[ -]*?){13,19}\\b")
    private val emailRegex = Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}")
    private val otpRegex = Regex("\\b(codigo|code|otp|pin|token|verificacao)\\s*[:#-]?\\s*\\d{4,8}\\b", RegexOption.IGNORE_CASE)
    private val phoneRegex = Regex("\\+?(?:258|\\d{1,3})?[\\s.-]?\\d{2,3}[\\s.-]?\\d{3}[\\s.-]?\\d{3,4}")

    fun sanitizeText(raw: String, isPasswordField: Boolean = false): String {
        if (isPasswordField) return "[CAMPO_PROTEGIDO]"
        if (raw.isBlank()) return ""
        var result = raw
        result = cardNumberRegex.replace(result, "[CARTAO_OCULTO]")
        result = otpRegex.replace(result) { match ->
            val label = match.groupValues.getOrNull(1).orEmpty()
            "$label: [CODIGO_OCULTO]"
        }
        result = emailRegex.replace(result, "[EMAIL_OCULTO]")
        result = phoneRegex.replace(result) { match ->
            val digits = match.value.filter { it.isDigit() }
            if (digits.length >= 9) "[TELEFONE_OCULTO]" else match.value
        }
        return result.trim()
    }

    fun sanitizeSnapshot(snapshot: ScreenSnapshot): ScreenSnapshot {
        val sanitizedElements = snapshot.elements.map { element ->
            element.copy(
                text = sanitizeText(element.text, element.isPassword),
                contentDescription = sanitizeText(element.contentDescription, element.isPassword)
            )
        }
        val sanitizedTabs = snapshot.tabs.map { tab ->
            tab.copy(label = sanitizeText(tab.label, false))
        }
        return snapshot.copy(
            windowTitle = sanitizeText(snapshot.windowTitle, false),
            elements = sanitizedElements,
            tabs = sanitizedTabs
        )
    }
}
