package com.example.iaii.execution

import com.example.iaii.security.SafetyPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

sealed interface EnqueueResult {
    data class Added(val command: QueuedCommand, val position: Int) : EnqueueResult
    data class Rejected(val reason: String) : EnqueueResult
}

/**
 * Fila FIFO de comandos com controlo de estados e bloqueio de comandos
 * contraditórios simultâneos.
 */
class CommandQueue(
    private val maxSize: Int = 10
) {
    private val lock = Any()
    private val idCounter = AtomicLong(1L)
    private val fifo = ArrayDeque<QueuedCommand>()

    private val _pending = MutableStateFlow<List<QueuedCommand>>(emptyList())
    val pending: StateFlow<List<QueuedCommand>> = _pending.asStateFlow()

    private val _activeCommand = MutableStateFlow<QueuedCommand?>(null)
    val activeCommand: StateFlow<QueuedCommand?> = _activeCommand.asStateFlow()

    private val _state = MutableStateFlow(AssistantState.READY)
    val state: StateFlow<AssistantState> = _state.asStateFlow()

    fun setState(newState: AssistantState) {
        _state.value = newState
    }

    fun enqueue(rawText: String): EnqueueResult {
        val text = rawText.trim()
        if (text.isEmpty()) {
            return EnqueueResult.Rejected("Comando vazio.")
        }
        synchronized(lock) {
            if (fifo.size >= maxSize) {
                return EnqueueResult.Rejected("Fila cheia (máximo $maxSize comandos).")
            }
            val current = _activeCommand.value
            if (current != null && areContradictory(current.text, text)) {
                return EnqueueResult.Rejected(
                    "Comando contraditório com a operação atual (\"${current.text}\"). Cancele primeiro."
                )
            }
            val lastQueued = fifo.lastOrNull()
            if (lastQueued != null && areContradictory(lastQueued.text, text)) {
                return EnqueueResult.Rejected(
                    "Comando contraditório com o último pedido na fila (\"${lastQueued.text}\")."
                )
            }
            val command = QueuedCommand(id = idCounter.getAndIncrement(), text = text)
            fifo.addLast(command)
            _pending.value = fifo.toList()
            return EnqueueResult.Added(command, fifo.size)
        }
    }

    fun pollNext(): QueuedCommand? {
        synchronized(lock) {
            val next = fifo.removeFirstOrNull()
            _activeCommand.value = next
            _pending.value = fifo.toList()
            return next
        }
    }

    fun completeActive() {
        synchronized(lock) {
            _activeCommand.value = null
            if (fifo.isEmpty() && _state.value != AssistantState.ERROR) {
                _state.value = AssistantState.READY
            }
        }
    }

    fun clearAllAndReset(targetState: AssistantState = AssistantState.READY) {
        synchronized(lock) {
            fifo.clear()
            _activeCommand.value = null
            _pending.value = emptyList()
            _state.value = targetState
        }
    }

    fun size(): Int = synchronized(lock) { fifo.size }

    private fun areContradictory(a: String, b: String): Boolean {
        val na = SafetyPolicy.normalize(a)
        val nb = SafetyPolicy.normalize(b)
        val oppositePairs = listOf(
            "ativa" to "desativa",
            "ligar" to "desligar",
            "liga" to "desliga",
            "abre" to "fecha",
            "abrir" to "fechar",
            "desce" to "sobe",
            "descer" to "subir",
            "seguinte" to "anterior",
            "avanca" to "volta",
            "direita" to "esquerda"
        )
        return oppositePairs.any { (x, y) ->
            (na.contains(x) && nb.contains(y)) || (na.contains(y) && nb.contains(x))
        }
    }
}
