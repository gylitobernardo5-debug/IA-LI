package com.example.iaii.ai

import com.example.iaii.applications.InstalledApp
import com.example.iaii.execution.ChatTurn

/**
 * Constrói prompts estruturados para compreensão natural em Português de Moçambique
 * (incluindo português informal, europeu e brasileiro) com envio mínimo de dados.
 */
object PromptBuilder {

    const val SYSTEM_PROMPT = """
Você é o motor de planeamento da IA Ii, um assistente Android nativo em Português de Moçambique.
Compreende também português informal, frases incompletas, erros de pronúncia, português europeu e brasileiro.
Responde APENAS em JSON válido (sem texto antes ou depois) seguindo exatamente este schema:
{
  "reply": "Frase curta e clara em português de Moçambique explicando o que vais fazer ou perguntando ao utilizador.",
  "needs_clarification": false,
  "clarification_question": "",
  "actions": [
    {
      "action": "open_app | find_and_click | type_text | swipe | scroll | long_click | back | home | read_screen | wait | verify_element",
      "target": "nome/pacote da app ou texto exato/aproximado do botão/opção",
      "text": "texto a escrever apenas para type_text",
      "direction": "up | down | left | right | next | previous (apenas para scroll/swipe)",
      "timeout_ms": 0
    }
  ]
}
Regras obrigatórias:
1. Se houver ambiguidade entre várias aplicações ou opções, define needs_clarification=true e pergunta qual delas o utilizador pretende, com actions=[].
2. Nunca incluas ações fora da lista permitida.
3. Não executes pagamentos, compras, eliminações, publicações ou envios sem refletir claramente o alvo em target/text para confirmação do utilizador.
4. Nunca tentes contornar bloqueios, PIN, biometria, permissões ou reiniciar o telemóvel.
5. Usa apenas o contexto textual/estrutural do ecrã fornecido; nunca peçes imagens ou capturas de ecrã.
6. Mantém os planos curtos, objetivos e direcionados ao comando.
"""

    fun buildUserPrompt(
        command: String,
        sanitizedScreenSummary: String?,
        relevantApps: List<InstalledApp>,
        recentHistory: List<ChatTurn>
    ): String {
        val sb = StringBuilder()
        if (recentHistory.isNotEmpty()) {
            sb.appendLine("CONTEXTO_CONVERSA_RECENTE:")
            recentHistory.takeLast(4).forEach { turn ->
                sb.appendLine("${turn.role.uppercase()}: ${turn.text.take(180)}")
            }
            sb.appendLine()
        }
        if (relevantApps.isNotEmpty()) {
            sb.appendLine("APLICACOES_CANDIDATAS_RELEVANTES:")
            relevantApps.forEach { app ->
                sb.appendLine("- ${app.label} (pacote: ${app.packageName}, categoria: ${app.categoryHint})")
            }
            sb.appendLine()
        }
        if (!sanitizedScreenSummary.isNullOrBlank()) {
            sb.appendLine("ESTRUTURA_ACESSIVEL_ATUAL (sem imagens, dados sensiveis ocultos):")
            sb.appendLine(sanitizedScreenSummary.take(2600))
            sb.appendLine()
        }
        sb.appendLine("COMANDO_DO_UTILIZADOR: $command")
        return sb.toString().trim()
    }
}
