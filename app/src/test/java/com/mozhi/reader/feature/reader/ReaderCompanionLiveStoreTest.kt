package com.mozhi.reader.feature.reader

import com.mozhi.reader.ai.agent.AgentEvent
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.ai.chat.CompanionChatKeepAlive
import com.mozhi.reader.ai.chat.GenerationActivitySnapshot
import com.mozhi.reader.ai.chat.collectKeepAliveLifecycle
import com.mozhi.reader.core.database.entity.MessageEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReaderCompanionLiveStoreTest {

    private fun withMainScope(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val mainDispatcher = executor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val appScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            block(appScope)
        } finally {
            appScope.cancel()
            Dispatchers.resetMain()
            mainDispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun streamSurvivesObserverDetachAndReattachShowsLiveStateAndCompletion() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val keepAliveStarts = AtomicInteger(0)
        val keepAliveCompletions = AtomicInteger(0)
        val fakeKeepAlive = object : CompanionChatKeepAlive() {
            override fun onGenerationStarted() {
                keepAliveStarts.incrementAndGet()
            }

            override fun onGenerationCompleted() {
                keepAliveCompletions.incrementAndGet()
            }
        }
        val store = ReaderCompanionLiveStore(appScope, chatRepo, fakeKeepAlive)
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        var completed = false

        val job = store.launchTurn(
            conversationId = 42L,
            runningStatus = { "正在$it…" },
            formatError = { it.message ?: "err" },
            missingSummaryMessage = "missing",
            tickIntervalMs = 16L,
            onCompleted = { completed = true },
            producer = { ReaderTurnStream(events.receiveAsFlow(), {}) }
        )
        assertEquals(1, keepAliveStarts.get())
        assertEquals(GenerationActivitySnapshot(activeCount = 1, completedCount = 0L), store.currentActivity())

        events.trySend(AgentEvent.RoundStarted("r1"))
        events.trySend(AgentEvent.Reasoning("thinking-1"))
        events.trySend(AgentEvent.ToolRun("c1", "search_book", "检索书中原文", "{}"))
        events.trySend(AgentEvent.ToolFinished("c1", "search_book", "检索书中原文", true, "", "hit"))
        events.trySend(AgentEvent.Text("Hello "))
        val mid = withTimeout(5_000) {
            store.observe(42L).first { state ->
                state != null &&
                    state.streamingText == "Hello " &&
                    state.streamingReasoning == "thinking-1" &&
                    state.executionSteps.singleOrNull()?.state == AgentStepState.SUCCEEDED
            }
        }
        assertNotNull(mid)
        assertTrue(mid!!.running)
        assertTrue(store.isRunning(42L))

        events.trySend(AgentEvent.Text("world!"))
        val saved = MessageEntity(id = 101L, conversationId = 42L, role = "assistant", content = "Hello world!", createdAt = 1L, clientRoundId = "r1")
        events.trySend(AgentEvent.RoundCommitted(saved))
        events.close()
        withTimeout(5_000) { job.join() }

        val done = store.stateOf(42L)
        assertNotNull(done)
        assertFalse(done!!.running)
        assertNull(done.streamingText)
        assertEquals(listOf(saved), done.committed)
        assertTrue(completed)
        assertFalse(store.isRunning(42L))
        assertEquals(1, keepAliveCompletions.get())
        assertEquals(GenerationActivitySnapshot(activeCount = 0, completedCount = 1L), store.currentActivity())
    }

    @Test
    fun stopFromNewViewModelPersistsPartialTextAndReasoning() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val partialRow = MessageEntity(
            id = 202L,
            conversationId = 7L,
            role = "assistant",
            content = "Partial answer",
            reasoningContent = "Partial thought",
            createdAt = 1L,
            clientRoundId = "r-stop"
        )
        coEvery {
            chatRepo.appendAssistantMessageGuarded(7L, "Partial answer", "r-stop", "Partial thought", any())
        } coAnswers {
            arg<() -> Unit>(4).invoke()
            partialRow
        }
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val events = Channel<AgentEvent>(Channel.UNLIMITED)

        store.launchTurn(
            conversationId = 7L,
            runningStatus = { it },
            formatError = { it.message ?: "err" },
            missingSummaryMessage = "missing",
            tickIntervalMs = 16L,
            producer = { ReaderTurnStream(events.receiveAsFlow(), {}) }
        )
        events.trySend(AgentEvent.RoundStarted("r-stop"))
        events.trySend(AgentEvent.Reasoning("Partial thought"))
        events.trySend(AgentEvent.Text("Partial answer"))
        withTimeout(5_000) {
            store.observe(7L).first { state ->
                state?.streamingText == "Partial answer" && state.streamingReasoning == "Partial thought"
            }
        }

        val afterSaveDone = CompletableDeferred<Unit>()
        store.stop(7L, "save fail: ", "empty") { afterSaveDone.complete(Unit) }
        withTimeout(5_000) {
            afterSaveDone.await()
            store.observe(7L).first { state ->
                state != null && !state.running && !state.isSavingStoppedReply && state.committed.contains(partialRow)
            }
        }

        coVerify(exactly = 1) {
            chatRepo.appendAssistantMessageGuarded(7L, "Partial answer", "r-stop", "Partial thought", any())
        }
        assertEquals(GenerationActivitySnapshot(activeCount = 0, completedCount = 0L), store.currentActivity())
        val state = store.stateOf(7L)!!
        assertFalse(state.running)
        assertNull(state.stoppedReply)
        assertEquals(listOf(partialRow), state.committed)
    }

    @Test
    fun errorKeepsPartialTextAndReasoningForReattach() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val events = Channel<AgentEvent>(Channel.UNLIMITED)

        val job = store.launchTurn(
            conversationId = 9L,
            runningStatus = { it },
            formatError = { "ERR:${it.message}" },
            missingSummaryMessage = "missing",
            tickIntervalMs = 16L,
            producer = { ReaderTurnStream(events.receiveAsFlow(), {}) }
        )
        events.trySend(AgentEvent.RoundStarted("r-err"))
        events.trySend(AgentEvent.Reasoning("plan"))
        events.trySend(AgentEvent.Text("half"))
        withTimeout(5_000) {
            store.observe(9L).first { state ->
                state?.streamingText == "half" && state.streamingReasoning == "plan"
            }
        }
        events.close(IllegalStateException("network dropped"))
        withTimeout(5_000) { job.join() }

        val state = store.stateOf(9L)!!
        assertFalse(state.running)
        assertEquals("half", state.streamingText)
        assertEquals("plan", state.streamingReasoning)
        assertEquals("ERR:network dropped", state.error)
        assertEquals(GenerationActivitySnapshot(activeCount = 0, completedCount = 0L), store.currentActivity())
    }

    @Test
    fun staleTurnCleanupAfterReplacementCannotClearNewTurnRunningOrBlockFrames() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val firstEntered = CompletableDeferred<Unit>()
        val oldCleanupParked = CompletableDeferred<Unit>()
        val releaseOldCleanup = CompletableDeferred<Unit>()
        val firstEvents = Channel<AgentEvent>(Channel.UNLIMITED)
        val secondEvents = Channel<AgentEvent>(Channel.UNLIMITED)

        val firstJob = store.launchTurn(
            conversationId = 123L,
            runningStatus = { it },
            formatError = { it.message ?: "err" },
            missingSummaryMessage = "missing",
            tickIntervalMs = 16L,
            producer = {
                ReaderTurnStream(
                    events = flow {
                        firstEntered.complete(Unit)
                        try {
                            emitAll(firstEvents.receiveAsFlow())
                        } finally {
                            withContext(NonCancellable) {
                                oldCleanupParked.complete(Unit)
                                releaseOldCleanup.await()
                            }
                        }
                    },
                    validateStream = {}
                )
            }
        )
        withTimeout(5_000) { firstEntered.await() }

        val secondJob = store.launchTurn(
            conversationId = 123L,
            runningStatus = { it },
            formatError = { it.message ?: "err" },
            missingSummaryMessage = "missing",
            tickIntervalMs = 16L,
            producer = { ReaderTurnStream(secondEvents.receiveAsFlow(), {}) }
        )
        withTimeout(5_000) { oldCleanupParked.await() }

        secondEvents.trySend(AgentEvent.RoundStarted("r-new"))
        secondEvents.trySend(AgentEvent.Text("new-1"))
        withTimeout(5_000) {
            store.observe(123L).first { it?.running == true && it.streamingText == "new-1" }
        }

        releaseOldCleanup.complete(Unit)
        withTimeout(5_000) { firstJob.join() }

        assertTrue(store.isRunning(123L))
        assertEquals(GenerationActivitySnapshot(activeCount = 1, completedCount = 0L), store.currentActivity())

        secondEvents.trySend(AgentEvent.Text("new-2"))
        withTimeout(5_000) {
            store.observe(123L).first { it?.running == true && it.streamingText == "new-1new-2" }
        }

        secondEvents.close()
        withTimeout(5_000) { secondJob.join() }

        assertFalse(store.isRunning(123L))
        assertEquals(GenerationActivitySnapshot(activeCount = 0, completedCount = 1L), store.currentActivity())
    }

    @Test
    fun stopAllStopsEveryActiveTurnSavesPartialAndDoesNotCountAsCompleted() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val row1 = MessageEntity(id = 301L, conversationId = 88L, role = "assistant", content = "partial-1", reasoningContent = "thought-1", createdAt = 1L, clientRoundId = "r-1")
        val row2 = MessageEntity(id = 302L, conversationId = 89L, role = "assistant", content = "partial-2", createdAt = 1L, clientRoundId = "r-2")
        coEvery { chatRepo.appendAssistantMessageGuarded(88L, "partial-1", "r-1", "thought-1", any()) } coAnswers {
            arg<() -> Unit>(4).invoke()
            row1
        }
        coEvery { chatRepo.appendAssistantMessageGuarded(89L, "partial-2", "r-2", "", any()) } coAnswers {
            arg<() -> Unit>(4).invoke()
            row2
        }
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val e1 = Channel<AgentEvent>(Channel.UNLIMITED)
        val e2 = Channel<AgentEvent>(Channel.UNLIMITED)

        val j1 = store.launchTurn(88L, { it }, { it.message ?: "err" }, "missing", 16L, stopSaveFailedPrefix = "fail:", stopEmptyReplyMessage = "empty") {
            ReaderTurnStream(e1.receiveAsFlow(), {})
        }
        val j2 = store.launchTurn(89L, { it }, { it.message ?: "err" }, "missing", 16L, stopSaveFailedPrefix = "fail:", stopEmptyReplyMessage = "empty") {
            ReaderTurnStream(e2.receiveAsFlow(), {})
        }
        e1.trySend(AgentEvent.RoundStarted("r-1"))
        e1.trySend(AgentEvent.Reasoning("thought-1"))
        e1.trySend(AgentEvent.Text("partial-1"))
        e2.trySend(AgentEvent.RoundStarted("r-2"))
        e2.trySend(AgentEvent.Text("partial-2"))
        withTimeout(5_000) {
            store.observe(88L).first { it?.streamingText == "partial-1" && it.streamingReasoning == "thought-1" }
            store.observe(89L).first { it?.streamingText == "partial-2" }
        }
        assertEquals(2, store.currentActiveCount())

        store.stopAll()
        withTimeout(5_000) {
            j1.join()
            j2.join()
            store.observe(88L).first { it != null && !it.running && !it.isSavingStoppedReply && it.committed.contains(row1) }
            store.observe(89L).first { it != null && !it.running && !it.isSavingStoppedReply && it.committed.contains(row2) }
        }
        assertEquals(GenerationActivitySnapshot(activeCount = 0, completedCount = 0L), store.currentActivity())

        val e3 = Channel<AgentEvent>(Channel.UNLIMITED)
        val j3 = store.launchTurn(90L, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(e3.receiveAsFlow(), {})
        }
        j3.cancel()
        withTimeout(5_000) { j3.join() }
        assertFalse(store.isRunning(90L))
        assertEquals(0L, store.currentActivity().completedCount)

        val e4 = Channel<AgentEvent>(Channel.UNLIMITED)
        val j4 = store.launchTurn(91L, { it }, { it.message ?: "err" }, "missing", 16L, onCompleted = { error("callback failure") }) {
            ReaderTurnStream(e4.receiveAsFlow(), {})
        }
        e4.close()
        withTimeout(5_000) { j4.join() }
        assertFalse(store.isRunning(91L))
        assertEquals(0L, store.currentActivity().completedCount)

        val e5 = Channel<AgentEvent>(Channel.UNLIMITED)
        val j5 = store.launchTurn(92L, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(e5.receiveAsFlow(), {})
        }
        e5.close()
        withTimeout(5_000) { j5.join() }
        assertFalse(store.isRunning(92L))
        assertEquals(1L, store.currentActivity().completedCount)
    }

    @Test
    fun concurrentRetryStoppedReplyClaimsFailedDraftExactlyOnceAndClearCannotDropSavingState() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val conversationId = 304L
        val attemptCount = AtomicInteger(0)
        val retrySaveCalls = AtomicInteger(0)
        val retrySaveStarted = CompletableDeferred<Unit>()
        val releaseRetrySave = CompletableDeferred<Unit>()
        val afterSaveCount = AtomicInteger(0)
        val afterSaveDone = CompletableDeferred<Unit>()
        val savedRow = MessageEntity(
            id = 404L,
            conversationId = conversationId,
            role = "assistant",
            content = "partial-reply",
            createdAt = 1L,
            clientRoundId = "r-save"
        )
        coEvery {
            chatRepo.appendAssistantMessageGuarded(conversationId, "partial-reply", "r-save", "", any())
        } coAnswers {
            if (attemptCount.incrementAndGet() == 1) {
                throw IllegalStateException("transient io failure")
            }
            retrySaveCalls.incrementAndGet()
            retrySaveStarted.complete(Unit)
            releaseRetrySave.await()
            arg<() -> Unit>(4).invoke()
            savedRow
        }

        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val events = Channel<AgentEvent>(Channel.UNLIMITED)

        store.launchTurn(conversationId, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(events.receiveAsFlow(), {})
        }
        events.trySend(AgentEvent.RoundStarted("r-save"))
        events.trySend(AgentEvent.Text("partial-reply"))
        withTimeout(5_000) {
            store.observe(conversationId).first { it?.running == true && it.streamingText == "partial-reply" }
        }

        store.stop(conversationId, "fail:", "empty") { afterSaveCount.incrementAndGet() }
        withTimeout(5_000) {
            store.observe(conversationId).first {
                it != null && !it.isSavingStoppedReply && it.stoppedReply != null && it.error != null
            }
        }

        val barrier = CyclicBarrier(4)
        coroutineScope {
            val retries = (0 until 4).map {
                launch(Dispatchers.Default) {
                    barrier.await(5, TimeUnit.SECONDS)
                    store.retryStoppedReply(conversationId, "fail:", "empty") {
                        afterSaveCount.incrementAndGet()
                        afterSaveDone.complete(Unit)
                    }
                }
            }
            retries.joinAll()
        }
        withTimeout(5_000) { retrySaveStarted.await() }

        assertTrue(store.isBusy(conversationId))
        store.discardStoppedReply(conversationId)
        store.clear(conversationId)

        val mid = store.stateOf(conversationId)
        assertNotNull(mid)
        assertTrue(mid!!.isSavingStoppedReply)
        assertNotNull(mid.stoppedReply)

        releaseRetrySave.complete(Unit)
        withTimeout(5_000) {
            afterSaveDone.await()
            store.observe(conversationId).first {
                it != null && !it.isSavingStoppedReply && it.stoppedReply == null && it.committed.contains(savedRow)
            }
        }

        assertEquals(1, retrySaveCalls.get())
        assertEquals(1, afterSaveCount.get())
        assertFalse(store.isBusy(conversationId))
        assertEquals(listOf(savedRow), store.stateOf(conversationId)?.committed)
    }

    @Test
    fun supersedingTurnWhilePreviousDraftIsSavingBlocksGuardedCommitAndCallback() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val conversationId = 306L
        val saveAStarted = CompletableDeferred<Unit>()
        val releaseSaveA = CompletableDeferred<Unit>()
        val saveAEnded = CompletableDeferred<Unit>()
        val saveBCompleted = CompletableDeferred<Unit>()
        var saveACommitted = false
        val rowA = MessageEntity(id = 505L, conversationId = conversationId, role = "assistant", content = "partial-A", createdAt = 1L, clientRoundId = "r-A")
        val rowB = MessageEntity(id = 506L, conversationId = conversationId, role = "assistant", content = "partial-B", createdAt = 2L, clientRoundId = "r-B")
        coEvery {
            chatRepo.appendAssistantMessageGuarded(conversationId, any(), any(), any(), any())
        } coAnswers {
            val roundId = arg<String?>(2)
            val validateCommit = arg<() -> Unit>(4)
            if (roundId == "r-A") {
                saveAStarted.complete(Unit)
                releaseSaveA.await()
                try {
                    validateCommit()
                    saveACommitted = true
                    rowA
                } finally {
                    saveAEnded.complete(Unit)
                }
            } else {
                validateCommit()
                rowB
            }
        }
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val eventsA = Channel<AgentEvent>(Channel.UNLIMITED)
        val eventsB = Channel<AgentEvent>(Channel.UNLIMITED)
        val afterSaveA = AtomicInteger(0)
        val afterSaveB = AtomicInteger(0)

        store.launchTurn(conversationId, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(eventsA.receiveAsFlow(), {})
        }
        eventsA.trySend(AgentEvent.RoundStarted("r-A"))
        eventsA.trySend(AgentEvent.Text("partial-A"))
        withTimeout(5_000) {
            store.observe(conversationId).first { it?.running == true && it.streamingText == "partial-A" }
        }
        store.stop(conversationId, "fail:", "empty") { afterSaveA.incrementAndGet() }
        withTimeout(5_000) { saveAStarted.await() }

        store.launchTurn(conversationId, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(eventsB.receiveAsFlow(), {})
        }
        eventsB.trySend(AgentEvent.RoundStarted("r-B"))
        eventsB.trySend(AgentEvent.Text("partial-B"))
        withTimeout(5_000) {
            store.observe(conversationId).first { it?.running == true && it.streamingText == "partial-B" }
        }
        store.stop(conversationId, "fail:", "empty") {
            afterSaveB.incrementAndGet()
            saveBCompleted.complete(Unit)
        }
        withTimeout(5_000) {
            saveBCompleted.await()
            store.observe(conversationId).first { it != null && !it.isSavingStoppedReply && it.committed.contains(rowB) }
        }

        // Release A's IO call; validateCommit() must abort the stale commit before returning.
        releaseSaveA.complete(Unit)
        withTimeout(5_000) { saveAEnded.await() }

        assertFalse(saveACommitted)
        assertEquals(0, afterSaveA.get())
        assertEquals(1, afterSaveB.get())
        assertEquals(listOf(rowB), store.stateOf(conversationId)?.committed)
        assertFalse(store.isBusy(conversationId))
    }

    @Test
    fun discardAndMessageRemovalCannotCorruptRunningTurnAndCallbackRunsUnlocked() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        coEvery {
            chatRepo.appendAssistantMessageGuarded(305L, "old", "r-old", "", any())
        } throws IllegalStateException("keep old draft")
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val conversationId = 305L
        val oldEvents = Channel<AgentEvent>(Channel.UNLIMITED)
        val newEvents = Channel<AgentEvent>(Channel.UNLIMITED)
        val probeExecutor = Executors.newSingleThreadExecutor()
        val callbackObservedUnlocked = AtomicInteger(0)

        try {
            store.launchTurn(conversationId, { it }, { it.message ?: "err" }, "missing", 16L) {
                ReaderTurnStream(oldEvents.receiveAsFlow(), {})
            }
            oldEvents.trySend(AgentEvent.RoundStarted("r-old"))
            oldEvents.trySend(AgentEvent.Text("old"))
            withTimeout(5_000) {
                store.observe(conversationId).first { it?.running == true && it.streamingText == "old" }
            }
            store.stop(conversationId, "fail:", "empty")
            withTimeout(5_000) {
                store.observe(conversationId).first {
                    it != null && !it.isSavingStoppedReply && it.stoppedReply != null && it.error != null
                }
            }

            val barrier = CyclicBarrier(2)
            var newJob: kotlinx.coroutines.Job? = null
            coroutineScope {
                val cleanupJob = launch(Dispatchers.Default) {
                    barrier.await(5, TimeUnit.SECONDS)
                    store.discardStoppedReply(conversationId)
                    store.onMessagesRemoved(conversationId, emptySet(), setOf("r-old"))
                }
                val launchJob = launch(Dispatchers.Default) {
                    barrier.await(5, TimeUnit.SECONDS)
                    newJob = store.launchTurn(
                        conversationId = conversationId,
                        runningStatus = { name ->
                            // clearError acquires transitionLock via mutate(); completing promptly proves no lock is held here.
                            probeExecutor.submit { store.clearError(999_999L) }.get(1, TimeUnit.SECONDS)
                            callbackObservedUnlocked.incrementAndGet()
                            "running:$name"
                        },
                        formatError = { it.message ?: "err" },
                        missingSummaryMessage = "missing",
                        tickIntervalMs = 16L,
                        producer = { ReaderTurnStream(newEvents.receiveAsFlow(), {}) }
                    )
                }
                cleanupJob.join()
                launchJob.join()
            }

            newEvents.trySend(AgentEvent.RoundStarted("r-new"))
            newEvents.trySend(AgentEvent.ToolRun("c-new", "search_book", "lookup", "{}"))
            newEvents.trySend(AgentEvent.Text("new"))
            withTimeout(5_000) {
                store.observe(conversationId).first {
                    it?.running == true &&
                        it.liveEntryId == "r-new" &&
                        it.streamingText == "new" &&
                        it.executionSteps.singleOrNull()?.callId == "c-new"
                }
            }

            store.discardStoppedReply(conversationId)
            store.onMessagesRemoved(conversationId, emptySet(), setOf("r-old"))

            val live = store.stateOf(conversationId)
            assertNotNull(live)
            assertTrue(live!!.running)
            assertEquals("new", live.streamingText)
            assertEquals("c-new", live.executionSteps.singleOrNull()?.callId)
            assertEquals(1, callbackObservedUnlocked.get())

            newEvents.close()
            withTimeout(5_000) { newJob!!.join() }

            assertFalse(store.isRunning(conversationId))
            assertEquals(GenerationActivitySnapshot(activeCount = 0, completedCount = 1L), store.currentActivity())
        } finally {
            probeExecutor.shutdownNow()
        }
    }

    @Test
    fun stopAfterRoundStartedDoesNotMixPreviousRoundUiTextAndPruneProtectsRecentlyCompleted() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val recorded = Collections.synchronizedList(mutableListOf<Pair<String?, String>>())
        coEvery {
            chatRepo.appendAssistantMessageGuarded(any(), any(), any(), any(), any())
        } coAnswers {
            val content = secondArg<String>()
            val roundId = arg<String?>(2)
            arg<() -> Unit>(4).invoke()
            recorded.add(roundId to content)
            MessageEntity(id = 600L, conversationId = firstArg(), role = "assistant", content = content, createdAt = 1L, clientRoundId = roundId)
        }
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        val job = store.launchTurn(700L, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(events.receiveAsFlow(), {})
        }
        events.trySend(AgentEvent.RoundStarted("r-A"))
        events.trySend(AgentEvent.Text("text-from-A"))
        withTimeout(5_000) {
            store.observe(700L).first { it?.liveEntryId == "r-A" && it.streamingText == "text-from-A" }
        }
        // New round started in reducer without emitting any text yet; stop must NOT mix text-from-A into r-B.
        events.trySend(AgentEvent.RoundStarted("r-B"))
        withTimeout(5_000) {
            store.observe(700L).first { it?.liveEntryId == "r-B" }
        }
        store.stop(700L, "fail:", "empty")
        withTimeout(5_000) { job.join() }

        assertTrue("Expected no mixed draft save, got $recorded", recorded.isEmpty())
        assertNull(store.stateOf(700L)?.stoppedReply)

        // Start a long-running conversation 1 first, then finish 18 short conversations, then finish conversation 1.
        val longEvents = Channel<AgentEvent>(Channel.UNLIMITED)
        val longJob = store.launchTurn(1L, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(longEvents.receiveAsFlow(), {})
        }
        for (id in 2L..19L) {
            val ch = Channel<AgentEvent>(Channel.UNLIMITED)
            val j = store.launchTurn(id, { it }, { it.message ?: "err" }, "missing", 16L) {
                ReaderTurnStream(ch.receiveAsFlow(), {})
            }
            ch.close()
            withTimeout(5_000) { j.join() }
        }
        longEvents.close()
        withTimeout(5_000) { longJob.join() }

        // Conversation 1 completed most recently and must NOT be evicted in favor of older short conversations.
        assertNotNull(store.stateOf(1L))
        assertNull(store.stateOf(2L))
    }

    @Test
    fun failedSaveAndImmediateRetryCompleteSafelyWithoutAbaDowngrade() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val conversationId = 800L
        val attempt = AtomicInteger(0)
        val retryInFlight = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        val afterSaveDone = CompletableDeferred<Unit>()
        val savedRow = MessageEntity(id = 801L, conversationId = conversationId, role = "assistant", content = "retry-ok", createdAt = 1L, clientRoundId = "r-retry")
        coEvery {
            chatRepo.appendAssistantMessageGuarded(conversationId, "retry-ok", "r-retry", "", any())
        } coAnswers {
            if (attempt.incrementAndGet() == 1) {
                throw IllegalStateException("first failure")
            }
            retryInFlight.complete(Unit)
            releaseRetry.await()
            arg<() -> Unit>(4).invoke()
            savedRow
        }
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        store.launchTurn(conversationId, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(events.receiveAsFlow(), {})
        }
        events.trySend(AgentEvent.RoundStarted("r-retry"))
        events.trySend(AgentEvent.Text("retry-ok"))
        withTimeout(5_000) {
            store.observe(conversationId).first { it?.streamingText == "retry-ok" }
        }
        store.stop(conversationId, "fail:", "empty")
        withTimeout(5_000) {
            store.observe(conversationId).first { it != null && !it.isSavingStoppedReply && it.stoppedReply != null && it.error != null }
        }

        store.retryStoppedReply(conversationId, "fail:", "empty") { afterSaveDone.complete(Unit) }
        withTimeout(5_000) { retryInFlight.await() }
        assertTrue(store.isBusy(conversationId))
        releaseRetry.complete(Unit)
        withTimeout(5_000) {
            afterSaveDone.await()
            store.observe(conversationId).first { it != null && !it.isSavingStoppedReply && it.committed.contains(savedRow) }
        }
        assertFalse(store.isBusy(conversationId))
        assertNull(store.stateOf(conversationId)?.error)
        assertEquals(listOf(savedRow), store.stateOf(conversationId)?.committed)
    }

    @Test
    fun liveStoreActivityDrivesKeepAliveLifecycleForCompletionAndStopAll() = withMainScope { appScope ->
        val chatRepo = mockk<AiChatRepository>()
        val store = ReaderCompanionLiveStore(appScope, chatRepo)
        val e1 = Channel<AgentEvent>(Channel.UNLIMITED)
        val obs1Active = CompletableDeferred<Unit>()
        var announced = 0
        var stopped = 0

        val j1 = store.launchTurn(401L, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(e1.receiveAsFlow(), {})
        }
        val obs1 = appScope.launch {
            collectKeepAliveLifecycle(
                snapshots = store.activity,
                isStoppedByUser = { false },
                isInForeground = { false },
                initialGraceMs = 500L,
                onActive = { obs1Active.complete(Unit) },
                onAnnounceFinished = { announced++ },
                onStopSelf = { stopped++ }
            )
        }
        withTimeout(5_000) { obs1Active.await() }
        e1.close()
        withTimeout(5_000) {
            j1.join()
            obs1.join()
        }
        assertEquals(1, announced)
        assertEquals(1, stopped)

        val e2 = Channel<AgentEvent>(Channel.UNLIMITED)
        val obs2Active = CompletableDeferred<Unit>()
        val j2 = store.launchTurn(402L, { it }, { it.message ?: "err" }, "missing", 16L) {
            ReaderTurnStream(e2.receiveAsFlow(), {})
        }
        val obs2 = appScope.launch {
            collectKeepAliveLifecycle(
                snapshots = store.activity,
                isStoppedByUser = { false },
                isInForeground = { false },
                initialGraceMs = 500L,
                onActive = { obs2Active.complete(Unit) },
                onAnnounceFinished = { announced++ },
                onStopSelf = { stopped++ }
            )
        }
        withTimeout(5_000) { obs2Active.await() }
        store.stopAll()
        withTimeout(5_000) {
            j2.join()
            obs2.join()
        }
        assertEquals(1, announced)
        assertEquals(2, stopped)
    }
}
