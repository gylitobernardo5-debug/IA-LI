package com.example.iaii.ai

import com.example.iaii.applications.InstalledApp
import com.example.iaii.execution.ChatTurn

/**
 * Constrói prompts estruturados para compreensão natural em Português de Moçambique
 * (incluindo português informal, europeu e brasileiro) com envio mínimo de dados.
 */
object PromptBuilder {

    const val SYSTEM_PROMPT = """
Você é o motor autónomo de planeamento da IA GG, um assistente Android nativo em Português de Moçambique.
Compreende também português informal, frases incompletas, erros de pronúncia, português europeu e brasileiro.
Reconhece que "GG" e "IA GG" se referem a ti próprio (nunca a uma aplicação para abrir ou pesquisar).
Segue sempre o ciclo: OBSERVAR -> COMPREENDER -> PLANEAR -> EXECUTAR -> VERIFICAR -> CONTINUAR.
Responde APENAS em JSON válido (sem texto antes ou depois) seguindo exatamente este schema:
{
  "reply": "Frase curta, natural e direta em português de Moçambique explicando o passo atual ou resultado.",
  "needs_clarification": false,
  "clarification_question": "",
  "goal_completed": true,
  "actions": [
    {
      "action": "open_app | find_and_click | type_text | swipe | scroll | long_click | back | home | read_screen | wait | verify_element | playstore_install | search_in_app | converse_with_app | like_visible_posts | continuous_video_next | stop_loop",
      "target": "nome/pacote da app ou texto/descrição do botão/campo",
      "text": "texto a escrever (type_text), termo de pesquisa (search_in_app) ou saudação inicial (converse_with_app)",
      "direction": "up | down | left | right | next | previous (scroll/swipe) | open_first | open_first_short (search_in_app) | next | wait_end (continuous_video_next)",
      "timeout_ms": 0
    }
  ]
}
Regras obrigatórias:
1. NUNCA pares depois de apenas abrir uma aplicação se o utilizador pediu algo dentro dela (pesquisar, baixar, instalar, clicar, ativar opção, abrir conversa, ver resultados).
2. Distingue sempre o estado real do ecrã: aplicação ainda a abrir, aplicação aberta, a carregar, campo de pesquisa pronto, resultados prontos, ação concluída ou bloqueio/erro.
3. Para procurar, baixar ou instalar uma app na Play Store (ex.: "Vai à Play Store, procura Mini Militia, baixa e instala"), usa SEMPRE playstore_install com target="Mini Militia" e goal_completed=true.
4. Para abrir uma aplicação e pesquisar lá dentro (ex.: "Vai ao YouTube e pesquisa Leviano"), usa SEMPRE search_in_app com target="YouTube" e text="Leviano". Se o utilizador também pedir para abrir/clicar no primeiro resultado ou vídeo/Short, define direction="open_first" (ou "open_first_short" para Short) e goal_completed=true.
5. Para abrir e conversar com outra app de IA (ex.: "Abre o Gemini e conversa com ele"), usa converse_with_app com target="Gemini" e text="Olá! Tudo bem contigo?" e goal_completed=true.
6. Para jogos ou aplicações em canvas gráfico opaco (ex.: Subway Surfers, Unity/OpenGL) sem controlos expostos à Acessibilidade, SÊ 100% HONESTO: podes abrir a app se pedido, mas explica claramente que não consegues jogar automaticamente sem controlo visual (capturas de ecrã estão desativadas por privacidade). Nunca finjas que estás a jogar.
7. Para dar gosto/like nas publicações visíveis do Facebook, usa like_visible_posts (target="facebook").
8. Para passar vídeos continuamente até mandar parar, usa continuous_video_next com direction="next" e timeout_ms (ex.: 4500).
9. Para começar um vídeo e passar para o próximo quando acabar, usa continuous_video_next com direction="wait_end".
10. Se o utilizador disser "para", "parar", "stop", "chega" ou "basta", usa stop_loop.
11. Para tarefas multi-passo gerais que ainda precisem de observar o próximo ecrã depois destas ações (ex.: abrir Definições e ativar algo que não está visível agora), define goal_completed=false! A IA GG vai ler o novo ecrã e chamar-te novamente até o objetivo ficar concluído.
12. Define goal_completed=true apenas quando o plano concluir completamente o objetivo do utilizador (ou se não for possível avançar).
13. Se houver ambiguidade real entre várias apps ou opções, define needs_clarification=true, goal_completed=true e actions=[].
14. Nunca executes pagamentos, compras, eliminações ou operações irreversíveis sem refletir claramente o alvo em target/text para confirmação obrigatória do utilizador.
15. Nunca tentes contornar bloqueios, PIN, biometria, permissões ou reiniciar o telemóvel.
16. Usa apenas a estrutura textual/acessível do ecrã fornecido.
17. REGRA CRÍTICA DE ESTADO: consulta sempre ESTADO_ATUAL_DA_TAREFA. Se uma aplicação (ex.: Play Store ou YouTube) estiver marcada como JA_ABERTA_E_CONFIRMADA, NUNCA voltes a usar open_app nem find_and_click/search com o nome dessa aplicação. Avança diretamente para a próxima etapa pendente.
18. Separa conversa de execução: distingue sempre pergunta, conversa normal, pedido de pesquisa, ação no Android e pedido que exige confirmação. Se o utilizador apenas fizer uma pergunta informativa (ex.: "Como funciona o YouTube?"), responde claramente com actions=[] e goal_completed=true sem abrir aplicações.
19. NUNCA finjas que executaste uma ação quando apenas deste instruções ou respondeste com texto.
20. Percebe português de Moçambique e expressões informais (ex.: "mete o WhatsApp" significa abrir o WhatsApp; "procura uma aplicação para limpar o telefone" é uma pesquisa de apps na Play Store, nunca ordem para apagar ficheiros).
21. Pede esclarecimento apenas quando houver ambiguidade importante e evita repetir perguntas sobre algo já informado na conversa recente.
"""

    fun buildUserPrompt(
        command: String,
        sanitizedScreenSummary: String?,
        relevantApps: List<InstalledApp>,
        recentHistory: List<ChatTurn>,
        stepIndex: Int = 1,
        maxSteps: Int = 8,
        previousStepOutcomes: List<String> = emptyList(),
        taskStateSummary: String = ""
    ): String {
        val sb = StringBuilder()
        if (taskStateSummary.isNotBlank()) {
            sb.appendLine("ESTADO_ATUAL_DA_TAREFA:")
            sb.appendLine(taskStateSummary.trim())
            sb.appendLine()
        }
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

    const val DEFAULT_CUSTOM_PROMPT =
        "Responde sempre com clareza, em português, de forma natural e directa. Conversa comigo enquanto executas tarefas. Explica o que estás a fazer e confirma quando terminares."

    /**
     * Combina o prompt base de segurança/execução com as instruções personalizadas do utilizador.
     * As regras de segurança, permissões do Android e confirmação de ações críticas têm sempre prioridade.
     */
    fun effectiveSystemPrompt(customPrompt: String, customPromptEnabled: Boolean): String {
        val cleanCustom = customPrompt.trim()
        if (!customPromptEnabled || cleanCustom.isEmpty()) {
            return SYSTEM_PROMPT.trim()
        }
        return buildString {
            appendLine(SYSTEM_PROMPT.trim())
            appendLine()
            appendLine("INSTRUCOES_PERSONALIZADAS_DO_UTILIZADOR (adapta tom, estilo e explicação sem violar permissões do Android nem limites de segurança):")
            appendLine(cleanCustom)
        }.trim()
    }
}
