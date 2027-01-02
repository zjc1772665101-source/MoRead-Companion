package com.mozhi.reader.feature.reader

import com.mozhi.reader.ai.agent.AgentEvent
import com.mozhi.reader.ai.agent.ReadingPositionChangedException
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.ai.chat.CompanionChatKeepAlive
import com.mozhi.reader.ai.chat.GenerationActivitySnapshot
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.di.ApplicationScope
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Snapshot of an active, failed, or recently completed reader-companion generation turn.
 * Owned outside any ViewModel so leaving the chat/reader never drops streaming text,
 * reasoning, tool steps, or recovery drafts.
 */
data class ReaderLiveTurnState(
    val running: Boolean = false,
    val liveEntryId: String = "live-initial",
    val streamingText: String? = null,
    val streamingReasoning: String? = null,
    val toolStatus: String? = null,
    val executionSteps: List<AgentExecutionStep> = emptyList(),
    val committed: List<MessageEntity> = emptyList(),
    val stoppedReply: StoppedCompanionReply? = null,
    val isSavingStoppedReply: Boolean = false,
    val error: String? = null
)

data class ReaderTurnStream(
    val events: Flow<AgentEvent>,
    val validateStream: () -> Unit,
    val requirePlotSummary: Boolean = false
)

/**
 * Single source of truth for reader-companion background turns.
 *
 * Each conversation occupies exactly one mutually exclusive [TurnPhase] inside an immutable
 * [StoreState]. Every transition executes inside [mutate] with pure memory operations; all
 * cancellations, callbacks, formatters, and IO run outside the lock.
 */
@Singleton
class ReaderCompanionLiveStore @Inject constructor(
    @ApplicationScope private val applicationScope: CoroutineScope,
    private val chatRepository: AiChatRepository,
    private val keepAlive: CompanionChatKeepAlive
) {
    internal constructor(
        applicationScope: CoroutineScope,
        chatRepository: AiChatRepository
    ) : this(applicationScope, chatRepository, CompanionChatKeepAlive.NoOp)

    private data class StopConfig(
        val saveFailedPrefix: String,
        val emptyReplyMessage: String,
        val onAfterSave: suspend () -> Unit
    )

    private data class SaveTask(
        val attemptId: Long,
        val draft: StoppedCompanionReply,
        val config: StopConfig
    )

    private data class StopSideEffect(
        val cancelledJob: Job? = null,
        val saveTask: SaveTask? = null
    )

    private sealed interface TurnPhase {
        data object Idle : TurnPhase
        data class Running(
            val turnId: Long,
            val job: Job,
            val reducer: CompanionStreamingReducer,
            val stopConfig: StopConfig
        ) : TurnPhase
        data class SavingDraft(val attemptId: Long, val draft: StoppedCompanionReply) : TurnPhase
        data class FailedDraft(val draft: StoppedCompanionReply) : TurnPhase
    }

    private data class SessionRecord(
        val phase: TurnPhase = TurnPhase.Idle,
        val ui: ReaderLiveTurnState = ReaderLiveTurnState(),
        val updatedSeq: Long = 0L
    )

    private data class StoreState(
        val sessions: Map<Long, SessionRecord> = emptyMap(),
        val completedCount: Long = 0L
    ) {
        val activeCount: Int
            get() = sessions.values.count { it.phase is TurnPhase.Running }

        fun toActivity(): GenerationActivitySnapshot =
            GenerationActivitySnapshot(activeCount, completedCount)
    }

    private val transitionLock = Any()
    private val store = MutableStateFlow(StoreState())
    private val nextTurnId = AtomicLong(0L)
    private val nextSaveAttemptId = AtomicLong(0L)
    private val nextRecordSeq = AtomicLong(0L)
    private val nextLiveEntrySequence = AtomicLong(0L)

    val activity: Flow<GenerationActivitySnapshot> =
        store.map { it.toActivity() }.distinctUntilChanged()

    fun currentActivity(): GenerationActivitySnapshot = store.value.toActivity()

    fun currentActiveCount(): Int = store.value.activeCount

    fun observe(conversationId: Long): Flow<ReaderLiveTurnState?> =
        store.map { it.sessions[conversationId]?.ui }.distinctUntilChanged()

    fun stateOf(conversationId: Long): ReaderLiveTurnState? =
        store.value.sessions[conversationId]?.ui

    fun isRunning(conversationId: Long): Boolean =
        store.value.sessions[conversationId]?.phase is TurnPhase.Running

    fun isBusy(conversationId: Long): Boolean =
        store.value.sessions[conversationId]?.phase.let {
            it is TurnPhase.Running || it is TurnPhase.SavingDraft
        }

    fun newLiveEntryId(conversationId: Long): String =
        "live-$conversationId-${nextLiveEntrySequence.incrementAndGet()}"

    fun launchTurn(
        conversationId: Long,
        runningStatus: (String) -> String,
        formatError: (Throwable) -> String,
        missingSummaryMessage: String,
        tickIntervalMs: Long = 0L,
        onCompleted: suspend () -> Unit = {},
        onError: suspend (Throwable) -> Unit = {},
        stopSaveFailedPrefix: String = "",
        stopEmptyReplyMessage: String = "",
        onAfterExternalStop: suspend () -> Unit = {},
        producer: suspend (liveEntryId: String) -> ReaderTurnStream
    ): Job {
        val turnId = nextTurnId.incrementAndGet()
        val entryId = newLiveEntryId(conversationId)
        val reducer = CompanionStreamingReducer()
        val stopConfig = StopConfig(stopSaveFailedPrefix, stopEmptyReplyMessage, onAfterExternalStop)
        val job = applicationScope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            var completedSuccessfully = false
            val runningStepLabels = linkedMapOf<String, String>()
            val ticker = if (tickIntervalMs > 0L) {
                launch {
                    while (isActive) {
                        delay(tickIntervalMs)
                        publishFrame(conversationId, turnId, reducer)
                    }
                }
            } else {
                launchStreamingTicker { publishFrame(conversationId, turnId, reducer) }
            }
            try {
                val stream = producer(entryId)
                stream.events
                    .buffer(Channel.BUFFERED)
                    .flowOn(Dispatchers.Default)
                    .collect { event ->
                        stream.validateStream()
                        reducer.reduce(event)
                        when (event) {
                            is AgentEvent.RoundStarted -> {
                                mutateIfRunning(conversationId, turnId) { ui ->
                                    ui.copy(
                                        liveEntryId = event.roundId,
                                        streamingText = "",
                                        streamingReasoning = null
                                    )
                                }
                            }
                            is AgentEvent.Text -> {
                                mutateIfRunning(conversationId, turnId) { ui ->
                                    if (ui.toolStatus != null) ui.copy(toolStatus = null) else ui
                                }
                            }
                            is AgentEvent.Reasoning -> Unit
                            is AgentEvent.RoundCommitted -> {
                                mutateIfRunning(conversationId, turnId) { ui ->
                                    val committed = (ui.committed + event.message)
                                        .distinctBy(MessageEntity::id)
                                        .sortedBy(MessageEntity::id)
                                    ui.copy(
                                        committed = committed,
                                        streamingText = "",
                                        streamingReasoning = null
                                    )
                                }
                            }
                            is AgentEvent.ToolRun -> {
                                val statusLabel = runningStatus(event.displayName)
                                runningStepLabels.remove(event.callId)
                                runningStepLabels[event.callId] = statusLabel
                                mutateIfRunning(conversationId, turnId) { ui ->
                                    ui.copy(
                                        toolStatus = statusLabel,
                                        executionSteps = ui.executionSteps
                                            .filterNot { step -> step.callId == event.callId } +
                                            AgentExecutionStep(
                                                callId = event.callId,
                                                toolName = event.toolName,
                                                displayName = event.displayName,
                                                state = AgentStepState.RUNNING,
                                                arguments = event.arguments
                                            )
                                    )
                                }
                            }
                            is AgentEvent.ToolFinished -> {
                                runningStepLabels.remove(event.callId)
                                val nextStatus = runningStepLabels.values.lastOrNull()
                                mutateIfRunning(conversationId, turnId) { ui ->
                                    ui.copy(
                                        toolStatus = nextStatus,
                                        executionSteps = ui.executionSteps.map { step ->
                                            if (step.callId == event.callId) {
                                                step.copy(
                                                    state = if (event.succeeded) AgentStepState.SUCCEEDED else AgentStepState.FAILED,
                                                    detail = event.detail,
                                                    resultPreview = event.resultPreview
                                                )
                                            } else step
                                        }
                                    )
                                }
                            }
                        }
                    }
                if (stream.requirePlotSummary) {
                    val missingSummary = mutate { current ->
                        val record = current.sessions[conversationId]
                        if (record?.phase !is TurnPhase.Running || record.phase.turnId != turnId) {
                            throw CancellationException("Turn superseded")
                        }
                        val missing = record.ui.executionSteps.none {
                            it.toolName == "save_plot_summary" && it.state == AgentStepState.SUCCEEDED
                        }
                        current to missing
                    }
                    if (missingSummary) {
                        throw IllegalStateException(missingSummaryMessage)
                    }
                }
                reducer.clear()
                val stillOwner = mutateIfRunning(conversationId, turnId) { ui ->
                    ui.copy(
                        running = false,
                        streamingText = null,
                        streamingReasoning = null,
                        toolStatus = null,
                        error = null
                    )
                }
                if (!stillOwner) {
                    throw CancellationException("Turn superseded")
                }
                onCompleted()
                completedSuccessfully = true
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (error is ReadingPositionChangedException) reducer.clear()
                val snapshot = reducer.snapshot()
                val partialText = snapshot.text.takeIf(String::isNotBlank)
                val partialReasoning = snapshot.reasoning.takeIf(String::isNotBlank)
                val formattedError = formatError(error)
                val stillOwner = mutateIfRunning(conversationId, turnId) { ui ->
                    ui.copy(
                        running = false,
                        toolStatus = null,
                        streamingText = partialText,
                        streamingReasoning = partialReasoning,
                        error = formattedError
                    )
                }
                if (stillOwner) {
                    onError(error)
                }
            } finally {
                ticker.cancel()
                finishTurn(conversationId, turnId, succeeded = completedSuccessfully)
            }
        }

        val previousJob = mutate { current ->
            val prev = (current.sessions[conversationId]?.phase as? TurnPhase.Running)?.job
            val record = SessionRecord(
                phase = TurnPhase.Running(turnId, job, reducer, stopConfig),
                ui = ReaderLiveTurnState(
                    running = true,
                    liveEntryId = entryId,
                    streamingText = "",
                    streamingReasoning = null
                ),
                updatedSeq = nextRecordSeq.incrementAndGet()
            )
            current.copy(sessions = current.sessions + (conversationId to record)) to prev
        }
        previousJob?.cancel()
        job.invokeOnCompletion {
            // Covers cancellation before the coroutine body enters try/finally (e.g. before first dispatch).
            finishTurn(conversationId, turnId, succeeded = false)
        }
        val isOwner = store.value.sessions[conversationId]?.phase.let {
            it is TurnPhase.Running && it.turnId == turnId
        }
        if (isOwner) {
            keepAlive.onGenerationStarted()
            job.start()
        } else {
            job.cancel()
        }
        return job
    }

    fun stop(
        conversationId: Long,
        saveFailedPrefix: String,
        emptyReplyMessage: String,
        onAfterSave: suspend () -> Unit = {}
    ) {
        val config = StopConfig(saveFailedPrefix, emptyReplyMessage, onAfterSave)
        val effect = mutate { current -> stopOne(current, conversationId, overrideConfig = config) }
        effect.cancelledJob?.cancel()
        effect.saveTask?.let { launchSaveDraft(it, effect.cancelledJob) }
    }

    /** Stops every currently running reader-companion turn and persists any partial text atomically. */
    fun stopAll() {
        val effects = mutate { current ->
            var next = current
            val collected = mutableListOf<StopSideEffect>()
            val runningIds = current.sessions.entries
                .filter { it.value.phase is TurnPhase.Running }
                .map { it.key }
            for (id in runningIds) {
                val (updated, effect) = stopOne(next, id, overrideConfig = null)
                next = updated
                collected.add(effect)
            }
            next to collected
        }
        effects.forEach { it.cancelledJob?.cancel() }
        effects.forEach { effect ->
            effect.saveTask?.let { launchSaveDraft(it, effect.cancelledJob) }
        }
    }

    fun retryStoppedReply(
        conversationId: Long,
        saveFailedPrefix: String,
        emptyReplyMessage: String,
        onAfterSave: suspend () -> Unit = {}
    ) {
        val task = mutate { current ->
            val record = current.sessions[conversationId] ?: return@mutate current to null
            val failed = record.phase as? TurnPhase.FailedDraft ?: return@mutate current to null
            val attemptId = nextSaveAttemptId.incrementAndGet()
            val nextRecord = SessionRecord(
                phase = TurnPhase.SavingDraft(attemptId, failed.draft),
                ui = record.ui.copy(isSavingStoppedReply = true, error = null),
                updatedSeq = nextRecordSeq.incrementAndGet()
            )
            current.copy(sessions = current.sessions + (conversationId to nextRecord)) to
                SaveTask(attemptId, failed.draft, StopConfig(saveFailedPrefix, emptyReplyMessage, onAfterSave))
        } ?: return
        launchSaveDraft(task, cancelledJob = null)
    }

    fun discardStoppedReply(conversationId: Long) {
        mutate { current ->
            val record = current.sessions[conversationId] ?: return@mutate current to Unit
            if (record.phase !is TurnPhase.FailedDraft) return@mutate current to Unit
            val nextRecord = SessionRecord(
                phase = TurnPhase.Idle,
                ui = record.ui.copy(
                    stoppedReply = null,
                    isSavingStoppedReply = false,
                    streamingText = null,
                    streamingReasoning = null,
                    error = null
                ),
                updatedSeq = nextRecordSeq.incrementAndGet()
            )
            current.copy(
                sessions = pruneFinished(current.sessions + (conversationId to nextRecord), protectedId = conversationId)
            ) to Unit
        }
    }

    fun clearError(conversationId: Long) {
        mutate { current ->
            val record = current.sessions[conversationId] ?: return@mutate current to Unit
            if (record.ui.error == null) return@mutate current to Unit
            val nextRecord = record.copy(ui = record.ui.copy(error = null), updatedSeq = nextRecordSeq.incrementAndGet())
            current.copy(sessions = current.sessions + (conversationId to nextRecord)) to Unit
        }
    }

    fun clear(conversationId: Long) {
        mutate { current ->
            val record = current.sessions[conversationId] ?: return@mutate current to Unit
            if (record.phase is TurnPhase.Running || record.phase is TurnPhase.SavingDraft) {
                return@mutate current to Unit
            }
            current.copy(sessions = current.sessions - conversationId) to Unit
        }
    }

    fun onMessagesRemoved(conversationId: Long, removedIds: Set<Long>, removedRoundIds: Set<String>) {
        mutate { current ->
            val record = current.sessions[conversationId] ?: return@mutate current to Unit
            val removesLiveRound = record.ui.liveEntryId in removedRoundIds
            val nextUi = record.ui.copy(
                committed = record.ui.committed.filterNot { row -> row.id in removedIds },
                executionSteps = if (removesLiveRound) emptyList() else record.ui.executionSteps,
                streamingText = if (removesLiveRound) null else record.ui.streamingText,
                streamingReasoning = if (removesLiveRound) null else record.ui.streamingReasoning,
                toolStatus = if (removesLiveRound) null else record.ui.toolStatus
            )
            current.copy(sessions = current.sessions + (conversationId to record.copy(ui = nextUi))) to Unit
        }
    }

    private fun stopOne(
        current: StoreState,
        conversationId: Long,
        overrideConfig: StopConfig?
    ): Pair<StoreState, StopSideEffect> {
        val record = current.sessions[conversationId] ?: return current to StopSideEffect()
        return when (val phase = record.phase) {
            is TurnPhase.Running -> {
                // Only trust the authoritative reducer snapshot so a concurrent RoundStarted never mixes old UI text.
                val snapshot = phase.reducer.snapshot()
                val text = snapshot.text
                val reasoning = snapshot.reasoning
                val roundId = snapshot.roundId ?: record.ui.liveEntryId.ifBlank { newLiveEntryId(conversationId) }
                val draft = StoppedCompanionReply(conversationId, roundId, text, reasoning)
                val hasPartial = draft.text.isNotBlank() || draft.reasoning.isNotBlank()
                val attemptId = if (hasPartial) nextSaveAttemptId.incrementAndGet() else 0L
                val nextPhase = if (hasPartial) TurnPhase.SavingDraft(attemptId, draft) else TurnPhase.Idle
                val nextUi = record.ui.copy(
                    running = false,
                    stoppedReply = draft.takeIf { hasPartial },
                    isSavingStoppedReply = hasPartial,
                    streamingText = draft.text.takeIf(String::isNotBlank),
                    streamingReasoning = draft.reasoning.takeIf(String::isNotBlank),
                    toolStatus = null,
                    error = null
                )
                val nextSessions = current.sessions + (
                    conversationId to SessionRecord(nextPhase, nextUi, nextRecordSeq.incrementAndGet())
                )
                val config = overrideConfig ?: phase.stopConfig
                val saveTask = if (hasPartial) SaveTask(attemptId, draft, config) else null
                current.copy(
                    sessions = if (hasPartial) nextSessions else pruneFinished(nextSessions, protectedId = conversationId)
                ) to StopSideEffect(cancelledJob = phase.job, saveTask = saveTask)
            }
            is TurnPhase.SavingDraft, is TurnPhase.FailedDraft -> current to StopSideEffect()
            is TurnPhase.Idle -> {
                if (overrideConfig == null) return current to StopSideEffect()
                val text = record.ui.streamingText.orEmpty()
                val reasoning = record.ui.streamingReasoning.orEmpty()
                if (text.isBlank() && reasoning.isBlank()) return current to StopSideEffect()
                val roundId = record.ui.liveEntryId.ifBlank { newLiveEntryId(conversationId) }
                val draft = StoppedCompanionReply(conversationId, roundId, text, reasoning)
                val attemptId = nextSaveAttemptId.incrementAndGet()
                val nextUi = record.ui.copy(
                    running = false,
                    stoppedReply = draft,
                    isSavingStoppedReply = true,
                    streamingText = text.takeIf(String::isNotBlank),
                    streamingReasoning = reasoning.takeIf(String::isNotBlank),
                    toolStatus = null,
                    error = null
                )
                current.copy(
                    sessions = current.sessions + (
                        conversationId to SessionRecord(
                            TurnPhase.SavingDraft(attemptId, draft),
                            nextUi,
                            nextRecordSeq.incrementAndGet()
                        )
                    )
                ) to StopSideEffect(saveTask = SaveTask(attemptId, draft, overrideConfig))
            }
        }
    }

    private fun launchSaveDraft(task: SaveTask, cancelledJob: Job?) {
        val attemptId = task.attemptId
        val draft = task.draft
        val config = task.config
        val conversationId = draft.conversationId
        applicationScope.launch(Dispatchers.Main.immediate) {
            try {
                cancelledJob?.cancelAndJoin()
                val stillOwned = store.value.sessions[conversationId]?.phase.let {
                    it is TurnPhase.SavingDraft && it.attemptId == attemptId
                }
                if (!stillOwned) return@launch
                val saved = withContext(Dispatchers.IO) {
                    chatRepository.appendAssistantMessageGuarded(
                        draft.conversationId,
                        draft.text,
                        clientRoundId = draft.roundId,
                        reasoningContent = draft.reasoning
                    ) {
                        val ownsCommit = store.value.sessions[conversationId]?.phase.let {
                            it is TurnPhase.SavingDraft && it.attemptId == attemptId
                        }
                        if (!ownsCommit) {
                            throw CancellationException("Draft superseded")
                        }
                    }
                } ?: error(config.emptyReplyMessage)
                val applied = mutate { current ->
                    val record = current.sessions[conversationId] ?: return@mutate current to false
                    val phase = record.phase
                    if (phase !is TurnPhase.SavingDraft || phase.attemptId != attemptId) {
                        return@mutate current to false
                    }
                    val nextUi = record.ui.copy(
                        committed = (record.ui.committed + saved)
                            .distinctBy(MessageEntity::id)
                            .sortedBy(MessageEntity::id),
                        stoppedReply = null,
                        isSavingStoppedReply = false,
                        streamingText = null,
                        streamingReasoning = null,
                        error = null
                    )
                    val nextSessions = pruneFinished(
                        current.sessions + (
                            conversationId to SessionRecord(TurnPhase.Idle, nextUi, nextRecordSeq.incrementAndGet())
                        ),
                        protectedId = conversationId
                    )
                    current.copy(sessions = nextSessions) to true
                }
                if (applied) {
                    config.onAfterSave()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutate { current ->
                    val record = current.sessions[conversationId] ?: return@mutate current to Unit
                    val phase = record.phase
                    if (phase !is TurnPhase.SavingDraft || phase.attemptId != attemptId) {
                        return@mutate current to Unit
                    }
                    val nextUi = record.ui.copy(
                        isSavingStoppedReply = false,
                        streamingText = null,
                        streamingReasoning = null,
                        error = config.saveFailedPrefix + error.message.orEmpty()
                    )
                    current.copy(
                        sessions = current.sessions + (
                            conversationId to SessionRecord(
                                TurnPhase.FailedDraft(draft),
                                nextUi,
                                nextRecordSeq.incrementAndGet()
                            )
                        )
                    ) to Unit
                }
            } finally {
                mutate { current ->
                    val record = current.sessions[conversationId] ?: return@mutate current to Unit
                    val phase = record.phase
                    if (phase !is TurnPhase.SavingDraft || phase.attemptId != attemptId) {
                        return@mutate current to Unit
                    }
                    val nextUi = record.ui.copy(isSavingStoppedReply = false)
                    current.copy(
                        sessions = current.sessions + (
                            conversationId to SessionRecord(
                                TurnPhase.FailedDraft(draft),
                                nextUi,
                                nextRecordSeq.incrementAndGet()
                            )
                        )
                    ) to Unit
                }
            }
        }
    }

    private fun publishFrame(conversationId: Long, turnId: Long, reducer: CompanionStreamingReducer) {
        val frame = reducer.frame()
        mutateIfRunning(conversationId, turnId) { ui ->
            if (!ui.running || (ui.streamingText == frame.text && ui.streamingReasoning == frame.reasoning)) ui
            else ui.copy(streamingText = frame.text, streamingReasoning = frame.reasoning)
        }
    }

    private fun finishTurn(conversationId: Long, turnId: Long, succeeded: Boolean) {
        val didComplete = mutate { current ->
            val record = current.sessions[conversationId] ?: return@mutate current to false
            if (record.phase !is TurnPhase.Running || record.phase.turnId != turnId) {
                return@mutate current to false
            }
            val nextUi = if (record.ui.running) record.ui.copy(running = false, toolStatus = null) else record.ui
            val nextSessions = pruneFinished(
                current.sessions + (
                    conversationId to SessionRecord(TurnPhase.Idle, nextUi, nextRecordSeq.incrementAndGet())
                ),
                protectedId = conversationId
            )
            val nextCompleted = if (succeeded) current.completedCount + 1 else current.completedCount
            current.copy(sessions = nextSessions, completedCount = nextCompleted) to succeeded
        }
        if (didComplete) {
            keepAlive.onGenerationCompleted()
        }
    }

    private fun mutateIfRunning(
        conversationId: Long,
        turnId: Long,
        change: (ReaderLiveTurnState) -> ReaderLiveTurnState
    ): Boolean = mutate { current ->
        val record = current.sessions[conversationId] ?: return@mutate current to false
        if (record.phase !is TurnPhase.Running || record.phase.turnId != turnId) {
            return@mutate current to false
        }
        val nextUi = change(record.ui)
        if (nextUi === record.ui) {
            current to true
        } else {
            current.copy(
                sessions = current.sessions + (
                    conversationId to record.copy(ui = nextUi, updatedSeq = nextRecordSeq.incrementAndGet())
                )
            ) to true
        }
    }

    private inline fun <T> mutate(block: (StoreState) -> Pair<StoreState, T>): T =
        synchronized(transitionLock) {
            val current = store.value
            val (next, result) = block(current)
            if (next !== current) {
                store.value = next
            }
            result
        }

    private fun pruneFinished(
        sessions: Map<Long, SessionRecord>,
        protectedId: Long? = null
    ): Map<Long, SessionRecord> {
        val totalRemovable = sessions.values.count { record ->
            record.phase is TurnPhase.Idle &&
                !record.ui.running &&
                !record.ui.isSavingStoppedReply &&
                record.ui.stoppedReply == null &&
                record.ui.error == null
        }
        val excess = totalRemovable - MAX_RETAINED_FINISHED
        if (excess <= 0) return sessions
        val evictKeys = sessions.entries
            .filter { (id, record) ->
                id != protectedId &&
                    record.phase is TurnPhase.Idle &&
                    !record.ui.running &&
                    !record.ui.isSavingStoppedReply &&
                    record.ui.stoppedReply == null &&
                    record.ui.error == null
            }
            .sortedBy { it.value.updatedSeq }
            .take(excess)
            .map { it.key }
            .toSet()
        return if (evictKeys.isEmpty()) sessions else sessions - evictKeys
    }

    private companion object {
        const val MAX_RETAINED_FINISHED = 16
    }
}
