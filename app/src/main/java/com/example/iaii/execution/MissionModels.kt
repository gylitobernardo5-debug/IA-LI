package com.example.iaii.execution

import com.example.iaii.security.SafetyPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Estados formais de uma missão autónoma no GG Autonomous Device Agent.
 */
enum class MissionState(val labelPt: String) {
    QUEUED("Na fila"),
    PLANNING("A planear"),
    RUNNING("Em execução"),
    WAITING_SYSTEM_CONFIRMATION("A aguardar confirmação"),
    VERIFYING("A verificar"),
    RECOVERING("A recuperar"),
    PAUSED("Em pausa"),
    COMPLETED("Concluída"),
    FAILED("Falhou"),
    CANCELLED("Cancelada");

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

enum class MissionPriority(val labelPt: String, val weight: Int) {
    NORMAL("Normal", 0),
    URGENT("Urgente", 1)
}

enum class MissionConflictKind {
    NONE,
    CONTRADICTORY_ACTION,
    INCOMPATIBLE_TARGET
}

data class MissionRecord(
    val id: String,
    val commandText: String,
    val summary: String = "",
    val targetApp: String = "",
    val state: MissionState = MissionState.QUEUED,
    val priority: MissionPriority = MissionPriority.NORMAL,
    val currentStep: String = "",
    val failureReason: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

sealed interface MissionEnqueueResult {
    data class Added(
        val mission: MissionRecord,
        val position: Int,
        val acknowledgementPt: String
    ) : MissionEnqueueResult

    data class Rejected(
        val reason: String,
        val conflictKind: MissionConflictKind
    ) : MissionEnqueueResult
}

/**
 * Fila persistente em memória de missões autónomas com estados formais,
 * prioridade/urgência, deteção de tarefas incompatíveis e histórico recente.
 */
class MissionQueue(
    private val maxQueued: Int = 12,
    private val maxHistory: Int = 20
) {
    private val lock = Any()
    private val idCounter = AtomicLong(1L)
    private val ordered = mutableListOf<MissionRecord>()

    private val _missions = MutableStateFlow<List<MissionRecord>>(emptyList())
    val missions: StateFlow<List<MissionRecord>> = _missions.asStateFlow()

    private val _activeMission = MutableStateFlow<MissionRecord?>(null)
    val activeMission: StateFlow<MissionRecord?> = _activeMission.asStateFlow()

    fun enqueue(
        rawCommand: String,
        targetApp: String = "",
        priority: MissionPriority = MissionPriority.NORMAL,
        isCurrentlyExecuting: Boolean = false
    ): MissionEnqueueResult {
        val clean = rawCommand.trim()
        if (clean.isEmpty()) {
            return MissionEnqueueResult.Rejected("Pedido vazio.", MissionConflictKind.NONE)
        }
        synchronized(lock) {
            val queuedCount = ordered.count { it.state == MissionState.QUEUED }
            if (queuedCount >= maxQueued) {
                return MissionEnqueueResult.Rejected(
                    "Fila cheia (máximo $maxQueued missões em espera).",
                    MissionConflictKind.NONE
                )
            }

            val active = _activeMission.value
            if (active != null && !active.state.isTerminal) {
                val conflict = detectConflict(active.commandText, clean)
                if (conflict != MissionConflictKind.NONE && priority != MissionPriority.URGENT) {
                    return MissionEnqueueResult.Rejected(
                        "Tarefa incompatível com a missão atual (\"${active.commandText}\"). Cancela primeiro ou marca como urgente.",
                        conflict
                    )
                }
            }

            val lastQueued = ordered.lastOrNull { it.state == MissionState.QUEUED }
            if (lastQueued != null) {
                val conflict = detectConflict(lastQueued.commandText, clean)
                if (conflict == MissionConflictKind.CONTRADICTORY_ACTION) {
                    return MissionEnqueueResult.Rejected(
                        "Pedido contraditório com a missão na fila (\"${lastQueued.commandText}\").",
                        conflict
                    )
                }
            }

            val now = System.currentTimeMillis()
            val mission = MissionRecord(
                id = "m_${idCounter.getAndIncrement()}",
                commandText = clean,
                summary = clean.take(80),
                targetApp = targetApp.trim(),
                state = MissionState.QUEUED,
                priority = priority,
                currentStep = if (isCurrentlyExecuting) "Em espera na fila" else "Pronta para iniciar",
                createdAtMs = now,
                updatedAtMs = now
            )

            if (priority == MissionPriority.URGENT) {
                val firstNormalQueuedIdx = ordered.indexOfFirst {
                    it.state == MissionState.QUEUED && it.priority == MissionPriority.NORMAL
                }
                if (firstNormalQueuedIdx >= 0) {
                    ordered.add(firstNormalQueuedIdx, mission)
                } else {
                    ordered.add(mission)
                }
            } else {
                ordered.add(mission)
            }

            trimHistoryLocked()
            publishLocked()
            val position = ordered.filter { it.state == MissionState.QUEUED }.indexOfFirst { it.id == mission.id } + 1
            val ack = when {
                isCurrentlyExecuting && priority == MissionPriority.URGENT ->
                    "Está bem, coloquei isso com prioridade na fila (posição $position)."
                isCurrentlyExecuting ->
                    "Está bem, vou colocar isso na fila."
                else ->
                    "Está bem, vou tratar disso agora."
            }
            return MissionEnqueueResult.Added(mission, position.coerceAtLeast(1), ack)
        }
    }

    fun startNext(): MissionRecord? {
        synchronized(lock) {
            val idx = ordered.indexOfFirst { it.state == MissionState.QUEUED }
            if (idx < 0) return null
            val started = ordered[idx].copy(
                state = MissionState.PLANNING,
                currentStep = MissionState.PLANNING.labelPt,
                updatedAtMs = System.currentTimeMillis()
            )
            ordered[idx] = started
            _activeMission.value = started
            publishLocked()
            return started
        }
    }

    fun updateActive(
        newState: MissionState,
        step: String = "",
        targetApp: String = "",
        failureReason: String = ""
    ): MissionRecord? {
        synchronized(lock) {
            val current = _activeMission.value ?: return null
            val idx = ordered.indexOfFirst { it.id == current.id }
            if (idx < 0) return null
            val updated = current.copy(
                state = newState,
                currentStep = step.ifBlank { newState.labelPt },
                targetApp = targetApp.ifBlank { current.targetApp },
                failureReason = failureReason.ifBlank { current.failureReason },
                updatedAtMs = System.currentTimeMillis()
            )
            ordered[idx] = updated
            _activeMission.value = if (newState.isTerminal) null else updated
            trimHistoryLocked()
            publishLocked()
            return updated
        }
    }

    fun cancelMission(missionId: String, reason: String = "Cancelada pelo utilizador."): Boolean {
        synchronized(lock) {
            val idx = ordered.indexOfFirst { it.id == missionId }
            if (idx < 0) return false
            val target = ordered[idx]
            if (target.state.isTerminal) return false
            val updated = target.copy(
                state = MissionState.CANCELLED,
                currentStep = "Cancelada",
                failureReason = reason,
                updatedAtMs = System.currentTimeMillis()
            )
            ordered[idx] = updated
            if (_activeMission.value?.id == missionId) {
                _activeMission.value = null
            }
            trimHistoryLocked()
            publishLocked()
            return true
        }
    }

    fun cancelAllActiveAndQueued(reason: String = "Fila limpa pelo utilizador."): Int {
        synchronized(lock) {
            var count = 0
            val now = System.currentTimeMillis()
            for (i in ordered.indices) {
                val item = ordered[i]
                if (!item.state.isTerminal) {
                    ordered[i] = item.copy(
                        state = MissionState.CANCELLED,
                        currentStep = "Cancelada",
                        failureReason = reason,
                        updatedAtMs = now
                    )
                    count++
                }
            }
            _activeMission.value = null
            trimHistoryLocked()
            publishLocked()
            return count
        }
    }

    fun queuedCount(): Int = synchronized(lock) {
        ordered.count { it.state == MissionState.QUEUED }
    }

    fun detectConflict(existingCommand: String, incomingCommand: String): MissionConflictKind {
        val na = SafetyPolicy.normalize(existingCommand)
        val nb = SafetyPolicy.normalize(incomingCommand)

        val oppositePairs = listOf(
            "ativa" to "desativa",
            "ligar" to "desligar",
            "liga" to "desliga",
            "abre" to "fecha",
            "abrir" to "fechar",
            "instala" to "desinstala",
            "instalar" to "desinstalar",
            "desce" to "sobe",
            "seguinte" to "anterior",
            "avanca" to "volta",
            "direita" to "esquerda"
        )
        if (oppositePairs.any { (x, y) ->
                (containsWord(na, x) && containsWord(nb, y)) ||
                    (containsWord(na, y) && containsWord(nb, x))
            }
        ) {
            return MissionConflictKind.CONTRADICTORY_ACTION
        }

        val bothMutatePackage = (na.contains("desinstala") && nb.contains("instala")) ||
            (na.contains("instala") && nb.contains("desinstala"))
        if (bothMutatePackage) {
            return MissionConflictKind.INCOMPATIBLE_TARGET
        }
        return MissionConflictKind.NONE
    }

    private fun containsWord(text: String, word: String): Boolean {
        return Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(text)
    }

    private fun trimHistoryLocked() {
        val terminal = ordered.filter { it.state.isTerminal }
        if (terminal.size > maxHistory) {
            val toDrop = terminal.take(terminal.size - maxHistory).map { it.id }.toSet()
            ordered.removeAll { it.id in toDrop }
        }
    }

    private fun publishLocked() {
        _missions.value = ordered.toList()
    }
}
