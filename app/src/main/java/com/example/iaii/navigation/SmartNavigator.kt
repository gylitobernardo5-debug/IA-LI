package com.example.iaii.navigation

import com.example.iaii.accessibility.ScreenElement
import com.example.iaii.accessibility.ScreenSnapshot
import com.example.iaii.security.SafetyPolicy

sealed interface NavigationDecision {
    data class Found(val element: ScreenElement) : NavigationDecision
    data class Scroll(val direction: String, val reason: String) : NavigationDecision
    data class SwitchTab(val label: String, val reason: String) : NavigationDecision
    data class Exhausted(val reason: String) : NavigationDecision
}

/**
 * Motor de navegação orientada ao objetivo.
 * Controla ciclos infinitos, fingerprints de ecrãs repetidos, fim de página
 * e transição sistemática entre separadores.
 */
class SmartNavigator(
    private val maxSteps: Int = 8,
    private val preferredSelectors: List<String> = emptyList()
) {
    private val visitedFingerprints = mutableSetOf<String>()
    private val visitedTabs = mutableSetOf<String>()
    private var stepsTaken = 0

    fun reset() {
        visitedFingerprints.clear()
        visitedTabs.clear()
        stepsTaken = 0
    }

    fun decideNext(snapshot: ScreenSnapshot, goalText: String): NavigationDecision {
        val normalizedGoal = SafetyPolicy.normalize(goalText)
        if (normalizedGoal.isBlank()) {
            return NavigationDecision.Exhausted("Objetivo de navegação vazio.")
        }

        // 1. Verificar primeiro se o elemento já está visível no ecrã atual (dando prioridade à memória aprendida)
        val matched = findBestMatchingElement(snapshot, normalizedGoal)
            ?: findPreferredLearnedElement(snapshot, normalizedGoal)
        if (matched != null) {
            return NavigationDecision.Found(matched)
        }

        // 2. Verificar limite de passos
        if (stepsTaken >= maxSteps) {
            return NavigationDecision.Exhausted(
                "Limite de $maxSteps passos atingido sem encontrar \"$goalText\"."
            )
        }

        // 3. Registar fingerprint e detetar repetição de ecrã
        val alreadyVisited = !visitedFingerprints.add(snapshot.fingerprint)
        snapshot.currentTab?.let { visitedTabs.add(it.label.lowercase()) }

        // 4. Se não há repetição e há conteúdo abaixo, fazer scroll vertical orientado
        if (!alreadyVisited && snapshot.canScrollDown) {
            stepsTaken++
            return NavigationDecision.Scroll(
                direction = "down",
                reason = "A procurar \"$goalText\" abaixo na página atual."
            )
        }

        // 5. Se existe conteúdo à direita ou outros separadores ainda não visitados
        val nextUnvisitedTab = snapshot.tabs.firstOrNull { tab ->
            !tab.isSelected && tab.label.lowercase() !in visitedTabs
        }
        if (nextUnvisitedTab != null) {
            visitedTabs.add(nextUnvisitedTab.label.lowercase())
            stepsTaken++
            return NavigationDecision.SwitchTab(
                label = nextUnvisitedTab.label,
                reason = "A passar para o separador \"${nextUnvisitedTab.label}\" para procurar \"$goalText\"."
            )
        }

        if (!alreadyVisited && snapshot.canScrollRight) {
            stepsTaken++
            return NavigationDecision.Scroll(
                direction = "right",
                reason = "A avançar horizontalmente para procurar \"$goalText\"."
            )
        }

        if (!alreadyVisited && snapshot.canScrollUp) {
            stepsTaken++
            return NavigationDecision.Scroll(
                direction = "up",
                reason = "A voltar ao topo para verificar elementos acima."
            )
        }

        return NavigationDecision.Exhausted(
            if (alreadyVisited) {
                "Área já analisada sem encontrar \"$goalText\". Navegação interrompida para evitar ciclos."
            } else {
                "Cheguei ao fim do ecrã e dos separadores sem encontrar \"$goalText\"."
            }
        )
    }

    private fun findBestMatchingElement(
        snapshot: ScreenSnapshot,
        normalizedGoal: String
    ): ScreenElement? {
        val tokens = normalizedGoal.split(" ").filter { it.length >= 2 }
        var best: Pair<ScreenElement, Int>? = null
        for (el in snapshot.elements) {
            val label = SafetyPolicy.normalize(el.displayLabel)
            if (label.isBlank()) continue
            val score = when {
                label == normalizedGoal -> 100
                label.contains(normalizedGoal) -> 90
                tokens.isNotEmpty() && tokens.all { label.contains(it) } -> 80
                else -> 0
            }
            if (score > 0 && (best == null || score > best.second)) {
                best = el to score
            }
        }
        return best?.first
    }

    private fun findPreferredLearnedElement(
        snapshot: ScreenSnapshot,
        normalizedGoal: String
    ): ScreenElement? {
        if (preferredSelectors.isEmpty()) return null
        val goalTokens = normalizedGoal.split(" ").filter { it.length >= 3 }
        for (selector in preferredSelectors) {
            val normSel = SafetyPolicy.normalize(selector)
            if (normSel.isBlank()) continue
            val relevantToGoal = normSel == normalizedGoal ||
                normSel.contains(normalizedGoal) ||
                goalTokens.any { normSel.contains(it) }
            if (!relevantToGoal) continue
            val hit = snapshot.elements.firstOrNull { el ->
                val label = SafetyPolicy.normalize(el.displayLabel)
                el.isClickable && label.isNotBlank() && (label == normSel || label.contains(normSel))
            }
            if (hit != null) return hit
        }
        return null
    }
}
