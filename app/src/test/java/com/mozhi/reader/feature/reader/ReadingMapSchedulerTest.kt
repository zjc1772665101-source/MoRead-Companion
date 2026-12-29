package com.mozhi.reader.feature.reader

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.ai.client.AiTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReadingMapSchedulerTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        ShadowLog.clear()
    }

    @Test fun aLateReviewCannotOverwriteANewerReportOrClearANewDraft() {
        val worker = com.mozhi.reader.ai.knowledge.BookMapReportStore(context)
        val reader = com.mozhi.reader.ai.knowledge.BookMapReportStore(context)
        val first = com.mozhi.reader.ai.knowledge.BookMapReport("revision", emptyList())
        worker.update(52) { first }
        val newer = reader.update(52) { it!!.copy(repaired = setOf(3)) }
        assertNull(worker.update(52) { if (it == first) first.copy(reviewFailed = true) else null })
        assertEquals(newer, worker.read(52))
        assertEquals("next question", afterMapReviewReply("next question", "first question"))
        assertEquals("", afterMapReviewReply(" first question ", " first question "))
    }

    @Test fun concurrentWorkersKeepBothChapterReports() {
        val writers = List(2) { com.mozhi.reader.ai.knowledge.BookMapReportStore(context) }
        val start = java.util.concurrent.CyclicBarrier(2)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val finished = writers.mapIndexed { worker, store ->
                pool.submit {
                    start.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    repeat(8) { offset ->
                        store.update(54) { old ->
                            val report = old ?: com.mozhi.reader.ai.knowledge.BookMapReport("same", emptyList())
                            report.copy(repaired = report.repaired + (worker * 8 + offset))
                        }
                    }
                }
            }
            finished.forEach { it.get(15, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals((0 until 16).toSet(), writers[0].read(54)?.repaired)
        } finally { pool.shutdownNow() }
    }

    @Test fun backgroundReportIsDeliveredToAlreadyOpenReader() = kotlinx.coroutines.runBlocking {
        val writer = com.mozhi.reader.ai.knowledge.BookMapReportStore(context)
        val reader = com.mozhi.reader.ai.knowledge.BookMapReportStore(context)
        val subscribed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val next = com.mozhi.reader.ai.knowledge.BookMapReport("live", emptyList())
        val observed = async(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.withTimeout(10_000) {
                reader.observe(53).onEach { if (it == null) subscribed.complete(Unit) }.filterNotNull().first()
            }
        }
        kotlinx.coroutines.withTimeout(10_000) { subscribed.await() }
        writer.update(53) { next }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(next, observed.await())
    }

    @Test
    fun completedDoesNotEnqueueWhenFollowReadingIsDisabled() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val enqueued = mutableListOf<Pair<Long, Int>>()
        val scheduler = ReadingMapScheduler(context, scope, dispatcher) { _, bookId, chapter ->
            enqueued += bookId to chapter
        }
        try {
            scheduler.completed(bookId = 7L, chapterIndex = 3)
            testScheduler.advanceUntilIdle()

            assertTrue(enqueued.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun completedDoesNotEnqueueForNegativeChapterIndex() = runTest {
        AiTask.setFollowReading(context, true)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val enqueued = mutableListOf<Pair<Long, Int>>()
        val scheduler = ReadingMapScheduler(context, scope, dispatcher) { _, bookId, chapter ->
            enqueued += bookId to chapter
        }
        try {
            scheduler.completed(bookId = 7L, chapterIndex = -1)
            scheduler.completed(bookId = 7L, chapterIndex = -10)
            testScheduler.advanceUntilIdle()

            assertTrue(enqueued.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun completedEnqueuesOnlyTheFinishedChapterWithoutBackfilling() = runTest {
        AiTask.setFollowReading(context, true)
        assertTrue("followReading must persist", AiTask.followReading(context))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val enqueued = mutableListOf<Pair<Long, Int>>()
        val scheduler = ReadingMapScheduler(context, scope, dispatcher) { _, bookId, chapter ->
            enqueued += bookId to chapter
        }
        try {
            scheduler.completed(bookId = 42L, chapterIndex = 100)
            testScheduler.advanceUntilIdle()

            assertEquals(listOf(42L to 100), enqueued)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun completedSwallowsRegularExceptionAndNeverLogsSensitiveMessage() = runTest {
        AiTask.setFollowReading(context, true)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var completionCause: Throwable? = IllegalStateException("unset")
        val secret = "sensitive-book-title-and-key"
        val scheduler = ReadingMapScheduler(context, scope, dispatcher) { _, _, _ ->
            currentCoroutineContext().job.invokeOnCompletion { cause -> completionCause = cause }
            throw RuntimeException(secret)
        }
        try {
            scheduler.completed(bookId = 9L, chapterIndex = 5)
            testScheduler.advanceUntilIdle()

            assertNull(completionCause)
            val logs = ShadowLog.getLogsForTag("ReadingMap")
            assertTrue(logs.any { it.msg.contains("RuntimeException") })
            assertFalse(logs.any { it.msg.contains(secret) })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun completedRethrowsCancellationExceptionWithoutLoggingFailure() = runTest {
        AiTask.setFollowReading(context, true)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var completionCause: Throwable? = null
        val scheduler = ReadingMapScheduler(context, scope, dispatcher) { _, _, _ ->
            currentCoroutineContext().job.invokeOnCompletion { cause -> completionCause = cause }
            throw CancellationException("job-cancelled")
        }
        try {
            scheduler.completed(bookId = 9L, chapterIndex = 5)
            testScheduler.advanceUntilIdle()

            assertTrue(completionCause is CancellationException)
            assertEquals("job-cancelled", completionCause?.message)
            assertTrue(ShadowLog.getLogsForTag("ReadingMap").isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
