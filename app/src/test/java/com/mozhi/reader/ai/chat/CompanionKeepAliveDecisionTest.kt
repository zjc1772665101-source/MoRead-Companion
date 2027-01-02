package com.mozhi.reader.ai.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CompanionKeepAliveDecisionTest {

    @Test
    fun finalAtomicCompletionAnnouncesOnceInBackground() = runTest {
        val stream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 1, completedCount = 3L))
        var announced = 0
        var stopped = 0
        val job = launch {
            collectKeepAliveLifecycle(
                snapshots = stream,
                isStoppedByUser = { false },
                isInForeground = { false },
                initialGraceMs = 500L,
                onActive = {},
                onAnnounceFinished = { announced++ },
                onStopSelf = { stopped++ }
            )
        }
        runCurrent()
        stream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 4L)
        runCurrent()
        job.join()
        assertEquals(1, announced)
        assertEquals(1, stopped)
    }

    @Test
    fun cancelFailureTruncationForegroundAndManualStopNeverAnnounce() = runTest {
        // Case 1: cancelled/failed/truncated (completedCount unchanged)
        var announced = 0
        var stopped = 0
        val cancelStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 1, completedCount = 2L))
        val j1 = launch {
            collectKeepAliveLifecycle(cancelStream, { false }, { false }, 500L, {}, { announced++ }, { stopped++ })
        }
        runCurrent()
        cancelStream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 2L)
        runCurrent()
        j1.join()
        assertEquals(0, announced)
        assertEquals(1, stopped)

        // Case 2: user in foreground
        val fgStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 1, completedCount = 0L))
        val j2 = launch {
            collectKeepAliveLifecycle(fgStream, { false }, { true }, 500L, {}, { announced++ }, { stopped++ })
        }
        runCurrent()
        fgStream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 1L)
        runCurrent()
        j2.join()
        assertEquals(0, announced)
        assertEquals(2, stopped)

        // Case 3: user tapped Stop in notification
        val stopStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 1, completedCount = 0L))
        val j3 = launch {
            collectKeepAliveLifecycle(stopStream, { true }, { false }, 500L, {}, { announced++ }, { stopped++ })
        }
        runCurrent()
        stopStream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 1L)
        runCurrent()
        j3.join()
        assertEquals(0, announced)
        assertEquals(3, stopped)
    }

    @Test
    fun concurrentTurnsAnnounceOnceIfAtLeastOneSucceededAndNeverIfAllFailed() = runTest {
        var announced = 0
        val mixedStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 2, completedCount = 0L))
        val j1 = launch {
            collectKeepAliveLifecycle(mixedStream, { false }, { false }, 500L, {}, { announced++ }, {})
        }
        runCurrent()
        // First fails/cancels -> still 1 active, completed=0
        mixedStream.value = GenerationActivitySnapshot(activeCount = 1, completedCount = 0L)
        runCurrent()
        // Second succeeds atomically -> 0 active, completed=1
        mixedStream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 1L)
        runCurrent()
        j1.join()
        assertEquals(1, announced)

        val allFailedStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 2, completedCount = 5L))
        val j2 = launch {
            collectKeepAliveLifecycle(allFailedStream, { false }, { false }, 500L, {}, { announced++ }, {})
        }
        runCurrent()
        allFailedStream.value = GenerationActivitySnapshot(activeCount = 1, completedCount = 5L)
        runCurrent()
        allFailedStream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 5L)
        runCurrent()
        j2.join()
        assertEquals(1, announced)
    }

    @Test
    fun realTrackerAtomicEndDeliversZeroActiveAndIncrementedCountTogether() = runTest {
        val tracker = CompanionGenerationTracker()
        val gate = CompletableDeferred<Unit>()
        val turnJob = launch { gate.await() }
        tracker.begin(1L, turnJob)

        var announced = 0
        var stopped = 0
        val observer = launch {
            collectKeepAliveLifecycle(
                snapshots = tracker.activity,
                isStoppedByUser = { false },
                isInForeground = { false },
                initialGraceMs = 500L,
                onActive = {},
                onAnnounceFinished = { announced++ },
                onStopSelf = { stopped++ }
            )
        }
        runCurrent()
        tracker.end(1L, turnJob, succeeded = true)
        gate.complete(Unit)
        runCurrent()
        observer.join()

        assertEquals(0, tracker.currentActivity().activeCount)
        assertEquals(1L, tracker.currentActivity().completedCount)
        assertEquals(1, announced)
        assertEquals(1, stopped)

        // Grace window cancels when a turn becomes active before grace elapses.
        val tracker2 = CompanionGenerationTracker()
        var announced2 = 0
        val obs2 = launch {
            collectKeepAliveLifecycle(tracker2.activity, { false }, { false }, 500L, {}, { announced2++ }, {})
        }
        advanceTimeBy(200L)
        val turnJob2 = launch { CompletableDeferred<Unit>().await() }
        tracker2.begin(2L, turnJob2)
        runCurrent()
        advanceTimeBy(600L)
        runCurrent()
        tracker2.end(2L, turnJob2, succeeded = true)
        runCurrent()
        obs2.join()
        turnJob2.cancel()
        assertEquals(1, announced2)
    }

    @Test
    fun fastCompletionBeforeSubscriptionAndTransientZeroSnapshotAreHandledSafely() = runTest {
        // Case 1: Turn completed before service subscribed -> first snapshot is already (0, N+1) with baseline N.
        var announced = 0
        var stopped = 0
        val fastDoneStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 0, completedCount = 5L))
        val j1 = launch {
            collectKeepAliveLifecycle(
                snapshots = fastDoneStream,
                isStoppedByUser = { false },
                isInForeground = { false },
                initialGraceMs = 500L,
                onActive = {},
                onAnnounceFinished = { announced++ },
                onStopSelf = { stopped++ },
                initialBaselineCompletions = 4L,
                settleDebounceMs = 80L
            )
        }
        advanceTimeBy(100L)
        runCurrent()
        j1.join()
        assertEquals(1, announced)
        assertEquals(1, stopped)

        // Case 2: Fast cancellation/failure before service subscribed -> (0, N) with baseline N must NOT announce.
        val fastFailStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 0, completedCount = 4L))
        val j2 = launch {
            collectKeepAliveLifecycle(
                snapshots = fastFailStream,
                isStoppedByUser = { false },
                isInForeground = { false },
                initialGraceMs = 500L,
                onActive = {},
                onAnnounceFinished = { announced++ },
                onStopSelf = { stopped++ },
                initialBaselineCompletions = 4L,
                settleDebounceMs = 80L
            )
        }
        advanceTimeBy(600L)
        runCurrent()
        j2.join()
        assertEquals(1, announced)
        assertEquals(2, stopped)

        // Case 3: Transient zero snapshot while another source is still active must NOT stop or announce early.
        var activeNow = true
        val flapStream = MutableStateFlow(GenerationActivitySnapshot(activeCount = 1, completedCount = 10L))
        val j3 = launch {
            collectKeepAliveLifecycle(
                snapshots = flapStream,
                isStoppedByUser = { false },
                isInForeground = { false },
                initialGraceMs = 500L,
                onActive = {},
                onAnnounceFinished = { announced++ },
                onStopSelf = { stopped++ },
                settleDebounceMs = 80L,
                hasAnyActiveNow = { activeNow }
            )
        }
        runCurrent()
        flapStream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 10L)
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(1, announced)
        assertEquals(2, stopped)

        // Once genuinely idle with a completion, announce once and stop.
        activeNow = false
        flapStream.value = GenerationActivitySnapshot(activeCount = 1, completedCount = 10L)
        runCurrent()
        flapStream.value = GenerationActivitySnapshot(activeCount = 0, completedCount = 11L)
        advanceTimeBy(100L)
        runCurrent()
        j3.join()
        assertEquals(2, announced)
        assertEquals(3, stopped)
    }
}
