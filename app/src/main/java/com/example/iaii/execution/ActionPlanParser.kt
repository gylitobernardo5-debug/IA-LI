package com.example.iaii.execution

import org.json.JSONObject

sealed interface PlanParseResult {
    data class Valid(val plan: ActionPlan) : PlanParseResult
    data class Invalid(val reason: String) : PlanParseResult
}

/**
 * Converte a resposta estruturada JSON num ActionPlan validado por schema.
 * Rejeita comandos desconhecidos, JSON inválido ou estruturas fora do limite.
 */
object ActionPlanParser {

    private const val MAX_ACTIONS_PER_PLAN = 10

    fun parse(rawOutput: String): PlanParseResult {
        val cleanedJson = extractJsonObject(rawOutput)
            ?: return PlanParseResult.Invalid("A resposta do motor não contém JSON estruturado válido.")

        return try {
            val root = JSONObject(cleanedJson)
            val reply = root.optString("reply", "").trim()
            val needsClarification = root.optBoolean("needs_clarification", false)
            val clarificationQuestion = root.optString("clarification_question", "").trim()
            val goalCompleted = root.optBoolean("goal_completed", true)
            val actionsArray = root.optJSONArray("actions")

            val parsedActions = mutableListOf<PlannedAction>()
            if (actionsArray != null) {
                if (actionsArray.length() > MAX_ACTIONS_PER_PLAN) {
                    return PlanParseResult.Invalid(
                        "Plano excede o limite de segurança de $MAX_ACTIONS_PER_PLAN ações."
                    )
                }
                for (i in 0 until actionsArray.length()) {
                    val obj = actionsArray.optJSONObject(i)
                        ?: return PlanParseResult.Invalid("Ação #$i não é um objeto JSON válido.")
                    val rawActionName = obj.optString("action", "")
                    val actionType = ActionType.fromWireName(rawActionName)
                        ?: return PlanParseResult.Invalid(
                            "Ação não autorizada ou desconhecida: \"$rawActionName\"."
                        )
                    val target = obj.optString("target", "").trim().take(160)
                    val text = obj.optString("text", "").take(500)
                    val direction = obj.optString("direction", "").trim().lowercase().take(20)
                    val timeoutMs = obj.optLong("timeout_ms", 0L).coerceIn(0L, 10_000L)

                    parsedActions.add(
                        PlannedAction(
                            action = actionType,
                            target = target,
                            text = text,
                            direction = direction,
                            timeoutMs = timeoutMs
                        )
                    )
                }
            }

            PlanParseResult.Valid(
                ActionPlan(
                    reply = reply.ifBlank {
                        if (needsClarification && clarificationQuestion.isNotBlank()) {
                            clarificationQuestion
                        } else {
                            "Plano preparado."
                        }
                    },
                    needsClarification = needsClarification,
                    clarificationQuestion = clarificationQuestion,
                    actions = parsedActions,
                    goalCompleted = goalCompleted
                )
            )
        } catch (e: Exception) {
            PlanParseResult.Invalid("Erro ao validar schema JSON: ${e.localizedMessage ?: "formato inválido"}")
        }
    }

    private fun extractJsonObject(raw: String): String? {
        val trimmed = raw.trim()
        val unwrapped = trimmed
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (unwrapped.startsWith("{") && unwrapped.endsWith("}")) {
            return unwrapped
        }
        val firstBrace = unwrapped.indexOf('{')
        val lastBrace = unwrapped.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return unwrapped.substring(firstBrace, lastBrace + 1)
        }
        return null
    }
}
