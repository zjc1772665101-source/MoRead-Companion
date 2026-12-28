package com.mozhi.reader.ai.client

import kotlinx.coroutines.flow.*

/** Finish in-flight paid work, but do not start another map request while a reader is waiting. */
internal object ChatPriority {
    private val turns = MutableStateFlow(0)
    suspend fun awaitIdle() { turns.first { it == 0 } }

    fun <T> interactive(source: Flow<T>): Flow<T> = flow {
        turns.update { it + 1 }
        try { emitAll(source) } finally { turns.update { it - 1 } }
    }
}
