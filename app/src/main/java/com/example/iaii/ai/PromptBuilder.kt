package com.example.iaii.ai

import com.example.iaii.applications.InstalledApp
import com.example.iaii.execution.ChatTurn

/**
 * Constrói prompts estruturados para compreensão natural em Português de Moçambique
 * (incluindo português informal, europeu e brasileiro) com envio mínimo de dados.
 */
object PromptBuilder {

    const val SYSTEM_PROMPT = """
Você é o motor autónomo de planeamento da IA Ii, um assistente Android nativo em Português de Moçambique.
Compreende também português informal, frases incompletas, erros de pronúncia, português europeu e brasileiro.
Segue sempre o ciclo: OBSERVAR -> COMPREENDER -> PLANEAR -> EXECUTAR -> VERIFICAR -> CONTINUAR.
Responde APENAS em JSON válido (sem texto antes ou depois) seguindo exatamente este schema:
{
  "reply": "Frase curta, natural e direta em português de Moçambique explicando o passo atual ou resultado.",
  "needs_clarification": false,
  "clarification_question": "",
  "goal_completed": true,
  "actions": [
    {
      "action": "open_app | find_and_click | type_text | swipe | scroll | long_click | back | home | read_screen | wait | verify_element | playstore_install | search_in_app | like_visible_posts | continuous_video_next | stop_loop",
      "target": "nome/pacote da app ou texto/descrição do botão/campo",
      "text": "texto a escrever (type_text) ou termo de pesquisa (search_in_app)",
      "direction": "up | down | left | right | next | previous (scroll/swipe) OU next | wait_end (continuous_video_next)",
      "timeout_ms": 0
    }
  ]
}
Regras obrigatórias:
1. NUNCA pares depois de apenas abrir uma aplicação se o utilizador pediu algo dentro dela (pesquisar, baixar, instalar, clicar, ativar opção, abrir conversa, ver resultados).
2. Para procurar, baixar ou instalar uma app na Play Store (ex.: "Vai à Play Store, procura Mini Militia, baixa e instala"), usa SEMPRE playstore_install com target="Mini Militia" e goal_completed=true.
3. Para abrir uma aplicação e pesquisar lá dentro (ex.: "Vai ao YouTube e pesquisa Leviano", "Procura João no WhatsApp"), usa SEMPRE search_in_app com target="YouTube" (ou nome da app) e text="Leviano", e goal_completed=true.
4. Para dar gosto/like nas publicações visíveis do Facebook, usa like_visible_posts (target="facebook").
5. Para passar vídeos continuamente até mandar parar, usa continuous_video_next com direction="next" e timeout_ms (ex.: 4500).
6. Para começar um vídeo e passar para o próximo quando acabar, usa continuous_video_next com direction="wait_end".
7. Se o utilizador disser "para", "parar", "stop", "chega" ou "basta", usa stop_loop.
8. Para tarefas multi-passo gerais que ainda precisem de observar o próximo ecrã depois destas ações (ex.: abrir Definições e ativar algo que não está visível agora), define goal_completed=false! A IA Ii vai ler o novo ecrã e chamar-te novamente até o objetivo ficar concluído.
9. Define goal_completed=true apenas quando o plano concluir completamente o objetivo do utilizador (ou se não for possível avançar).
10. Se houver ambiguidade real entre várias apps ou opções, define needs_clarification=true, goal_completed=true e actions=[].
11. Nunca executes pagamentos, compras, eliminações ou operações irreversíveis sem refletir claramente o alvo em target/text para confirmação obrigatória do utilizador.
12. Nunca tentes contornar bloqueios, PIN, biometria, permissões ou reiniciar o telemóvel.
13. Usa apenas a estrutura textual/acessível do ecrã fornecido.
"""

    fun buildUserPrompt(
        command: String,
        sanitizedScreenSummary: String?,
        relevantApps: List<InstalledApp>,
        recentHistory: List<ChatTurn>,
        stepIndex: Int = 1,
        maxSteps: Int = 8,
        previousStepOutcomes: List<String> = emptyList()
    ): String {
        val sb = StringBuilder()
        if (stepIndex > 1 || previousStepOutcomes.isNotEmpty()) {
            sb.appendLine("CICLO_AUTONOMO: passo $stepIndex de $maxSteps (continua até o objetivo ficar concluído).")
            if (previousStepOutcomes.isNotEmpty()) {
                sb.appendLine("RESULTADOS_ANTERIORES:")
                previousStepOutcomes.takeLast(6).forEachIndexed { idx, line ->
                    sb.appendLine("${idx + 1}. $line")
                }
            }
            sb.appendLine()
        }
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
            sb.appendLine("ESTRUTURA_ACESSIVEL_ATUAL (dados sensíveis ocultos):")
            sb.appendLine(sanitizedScreenSummary.take(3000))
            sb.appendLine()
        }
        sb.appendLine("OBJETIVO_DO_UTILIZADOR: $command")
        return sb.toString().trim()
    }
}
