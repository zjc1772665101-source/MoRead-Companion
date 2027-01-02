package com.mozhi.reader.ai.chat

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Atomic view of active and successfully completed companion turns so observers never
 * see activeCount drop to zero before completedCount reflects that same completion.
 */
data class GenerationActivitySnapshot(
    val activeCount: Int = 0,
    val completedCount: Long = 0L
)

/**
 * 书库伴读（API / ACP）等无独立 LiveStore 会话的后台生成登记处。
 *
 * 单书伴读已由 ReaderCompanionLiveStore 作为唯一真源直接维护状态与保活计数，
 * 两者与 AcpSessionManager 在 CompanionChatKeepAliveService 中对称汇总，不再做双表同步。
 */
@Singleton
class CompanionGenerationTracker @Inject constructor(
    private val keepAlive: CompanionChatKeepAlive
) {
    internal constructor() : this(CompanionChatKeepAlive.NoOp)

    private data class TrackerState(
        val running: Map<Long, Job> = emptyMap(),
        val completedCount: Long = 0L
    )

    private val state = MutableStateFlow(TrackerState())

    val activity: Flow<GenerationActivitySnapshot> =
        state.map { GenerationActivitySnapshot(it.running.size, it.completedCount) }.distinctUntilChanged()

    val activeCount: Flow<Int> =
        state.map { it.running.size }.distinctUntilChanged()

    val completedCount: StateFlow<Long> = object : StateFlow<Long> {
        override val value: Long get() = state.value.completedCount
        override val replayCache: List<Long> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<Long>): Nothing {
            state.map { it.completedCount }.distinctUntilChanged().collect(collector)
            error("StateFlow collection terminated unexpectedly")
        }
    }

    fun currentActivity(): GenerationActivitySnapshot =
        state.value.let { GenerationActivitySnapshot(it.running.size, it.completedCount) }

    fun currentActiveCount(): Int = state.value.running.size

    fun observe(conversationId: Long): Flow<Boolean> =
        state.map { conversationId in it.running }.distinctUntilChanged()

    fun isActive(conversationId: Long): Boolean = conversationId in state.value.running

    fun begin(conversationId: Long, job: Job) {
        if (job.isCancelled || job.isCompleted) return
        var previous: Job?
        while (true) {
            val current = state.value
            previous = current.running[conversationId]
            if (state.compareAndSet(current, current.copy(running = current.running + (conversationId to job)))) {
                break
            }
        }
        if (previous != null && previous !== job) {
            previous.cancel()
        }
        if (job.isCancelled || job.isCompleted) {
            end(conversationId, job, succeeded = false)
            return
        }
        keepAlive.onGenerationStarted()
    }

    fun end(conversationId: Long, succeeded: Boolean = false) {
        var didComplete = false
        state.update { current ->
            if (conversationId !in current.running) {
                didComplete = false
                current
            } else {
                didComplete = succeeded
                current.copy(
                    running = current.running - conversationId,
                    completedCount = if (succeeded) current.completedCount + 1 else current.completedCount
                )
            }
        }
        if (didComplete) {
            keepAlive.onGenerationCompleted()
        }
    }

    /** Clears the marker only if it still belongs to [job], so a cancelled turn cannot clear a newer one. */
    fun end(conversationId: Long, job: Job, succeeded: Boolean = false) {
        var didComplete = false
        state.update { current ->
            if (current.running[conversationId] !== job) {
                didComplete = false
                current
            } else {
                didComplete = succeeded
                current.copy(
                    running = current.running - conversationId,
                    completedCount = if (succeeded) current.completedCount + 1 else current.completedCount
                )
            }
        }
        if (didComplete) {
            keepAlive.onGenerationCompleted()
        }
    }

    /** 停止某会话正在进行的生成；返回 true 表示确实有一轮被取消。 */
    fun cancel(conversationId: Long): Boolean {
        while (true) {
            val current = state.value
            val job = current.running[conversationId] ?: return false
            if (state.compareAndSet(current, current.copy(running = current.running - conversationId))) {
                job.cancel()
                return true
            }
        }
    }

    /** Cancels all active jobs tracked here and clears the registry. */
    fun cancelAll() {
        val snapshot: Map<Long, Job>
        while (true) {
            val current = state.value
            if (state.compareAndSet(current, current.copy(running = emptyMap()))) {
                snapshot = current.running
                break
            }
        }
        snapshot.values.forEach { it.cancel() }
    }
}
